import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { createReadStream } from 'node:fs';
import { stat } from 'node:fs/promises';
import path from 'node:path';
import { setTimeout } from 'node:timers/promises';

const key = 'KNU-Server-Manager-latest.dmg';
const tagPrefix = 'knu-server-v';
const start = '<!-- knu-server-manager-r2:start -->';
const end = '<!-- knu-server-manager-r2:end -->';
const sha256Pattern = /^[0-9a-f]{64}$/;

function configuration() {
  const required = ['KNU_R2_ACCOUNT_ID', 'KNU_R2_BUCKET', 'KNU_R2_PUBLIC_BASE_URL',
    'AWS_ACCESS_KEY_ID', 'AWS_SECRET_ACCESS_KEY'];
  const missing = required.filter(name => !process.env[name]);
  if (missing.length) throw new Error(`R2 배포 설정이 필요합니다. 누락된 환경 변수 ${missing.join(', ')}`);

  const account = process.env.KNU_R2_ACCOUNT_ID;
  if (!/^[0-9a-f]{32}$/.test(account)) throw new Error('KNU_R2_ACCOUNT_ID에 Cloudflare 계정 ID를 지정하세요.');
  const base = new URL(process.env.KNU_R2_PUBLIC_BASE_URL);
  if (base.protocol !== 'https:' || base.username || base.password || base.search || base.hash) {
    throw new Error('KNU_R2_PUBLIC_BASE_URL에 공개 HTTPS 주소를 지정하세요.');
  }
  base.pathname = `${base.pathname.replace(/\/+$/, '')}/`;
  return {
    endpoint: `https://${account}.r2.cloudflarestorage.com`,
    bucket: process.env.KNU_R2_BUCKET,
    url: new URL(key, base).href,
  };
}

function versionOf(tag) {
  const match = /^knu-server-v(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)$/.exec(tag);
  return match?.slice(1).map(Number);
}

function isNewer(version, than) {
  for (const [index, part] of version.entries()) {
    if (part !== than[index]) return part > than[index];
  }
  return false;
}

function run(command, args, input) {
  return execFileSync(command, args, {
    encoding: 'utf8', input, stdio: ['pipe', 'pipe', 'inherit'], maxBuffer: 16 * 1024 * 1024,
  });
}

function withoutDownload(body) {
  return (body ?? '').replace(/<!-- knu-server-manager-r2:start -->[\s\S]*?<!-- knu-server-manager-r2:end -->\n{0,2}/g, '');
}

async function verifyPublicDownload(url, object) {
  for (let attempt = 0; attempt < 5; attempt += 1) {
    try {
      const response = await fetch(url, { method: 'HEAD', redirect: 'error', signal: AbortSignal.timeout(10_000) });
      if (response.ok && response.headers.get('etag') === object.ETag
          && Number(response.headers.get('content-length')) === object.ContentLength) return;
    } catch {
      // A public endpoint can briefly be unavailable during publication.
    }
    if (attempt < 4) await setTimeout(2_000);
  }
  throw new Error('공개 주소에서 최신 DMG를 확인할 수 없습니다. R2 공개 도메인과 캐시 설정을 확인하세요.');
}

async function publish(tag, dmg, signed, commit) {
  const { endpoint, bucket, url } = configuration();
  const version = versionOf(tag);
  if (!version || !dmg || !['true', 'false'].includes(signed) || !/^[0-9a-f]{40}$/.test(commit)) {
    throw new Error('Usage: publish-r2-release.mjs knu-server-vX.Y.Z <file.dmg> <signed:true|false> <commit-sha>');
  }
  const repository = process.env.GITHUB_REPOSITORY;
  const gh = (args, input) => run('gh', args, input);
  const aws = (...args) => run('aws', ['--endpoint-url', endpoint, '--region', 'auto', ...args]);
  const releases = JSON.parse(gh(['api', '--paginate', '--slurp', `repos/${repository}/releases?per_page=100`])).flat();
  const managerReleases = releases.filter(release => versionOf(release.tag_name));

  if (managerReleases.some(release => !release.draft && !release.prerelease && isNewer(versionOf(release.tag_name), version))) {
    console.log(`${tag} 게시 건너뜀. GitHub에 더 최신 버전이 있습니다.`);
    return;
  }

  const head = () => JSON.parse(aws('s3api', 'head-object', '--bucket', bucket, '--key', key));
  const keys = JSON.parse(aws('s3api', 'list-objects-v2', '--bucket', bucket, '--prefix', key, '--query', 'Contents[].Key'));
  let object = keys?.includes(key) ? head() : null;
  if (object) {
    const activeVersion = versionOf(object.Metadata?.tag);
    if (!activeVersion) throw new Error(`R2의 ${key}에서 KNU 릴리스 버전을 확인할 수 없습니다.`);
    if (isNewer(activeVersion, version)) {
      console.log(`${tag} 게시 건너뜀. R2에 더 최신 버전이 있습니다.`);
      return;
    }
  }

  if (object?.Metadata.tag !== tag) {
    const filename = path.basename(dmg);
    if (!/^[A-Za-z0-9._-]+\.dmg$/.test(filename)) throw new Error('유효한 DMG 파일명이 필요합니다.');
    const { size } = await stat(dmg);
    const hash = createHash('sha256');
    for await (const bytes of createReadStream(dmg)) hash.update(bytes);
    const sha256 = hash.digest('hex');
    aws('s3', 'cp', dmg, `s3://${bucket}/${key}`, '--only-show-errors',
      '--cache-control', 'no-store', '--content-type', 'application/x-apple-diskimage',
      '--content-disposition', `attachment; filename="${filename}"`,
      '--metadata', `tag=${tag},commit=${commit},sha256=${sha256},signed=${signed}`);
    object = head();
    if (object.ContentLength !== size || object.Metadata?.sha256 !== sha256) {
      throw new Error('R2에 업로드된 DMG의 크기 또는 SHA-256 정보가 일치하지 않습니다.');
    }
  }

  // Reuse the committed object on a retry, including after notarization produced different bytes.
  if (object.Metadata?.tag !== tag || object.Metadata.commit !== commit
      || !sha256Pattern.test(object.Metadata.sha256) || !['true', 'false'].includes(object.Metadata.signed)
      || !(object.ContentLength > 0) || !object.ETag) {
    throw new Error('R2에 저장된 DMG의 릴리스 정보를 확인할 수 없습니다.');
  }
  await verifyPublicDownload(url, object);

  const body = [start, '## KNU Server Manager 다운로드', '', `[최신 macOS 설치 파일 다운로드 (DMG)](${url})`, '',
    `SHA-256 \`${object.Metadata.sha256}\``, end].join('\n');
  const current = managerReleases.find(release => release.tag_name === tag);
  if (current) {
    const previousBody = withoutDownload(current.body);
    const notes = previousBody ? `${body}\n\n${previousBody}` : body;
    gh(['release', 'edit', tag, '--repo', repository, '--latest', '--draft=false', '--prerelease=false', '--notes-file', '-'], notes);
  } else {
    const title = `KNU Server Manager ${version.join('.')}${object.Metadata.signed === 'true' ? '' : ' (unsigned)'}`;
    gh(['release', 'create', tag, '--repo', repository, '--verify-tag', '--latest', '--title', title,
      '--generate-notes', '--notes-file', '-'], body);
  }

  for (const release of managerReleases.filter(release => release.tag_name !== tag && release.body?.includes(start))) {
    gh(['api', '--method', 'PATCH', `repos/${repository}/releases/${release.id}`, '--input', '-'],
      JSON.stringify({ body: withoutDownload(release.body) }));
  }
  console.log(`${tag}의 최신 DMG 다운로드를 GitHub Releases에 게시했습니다.`);
}

try {
  const [tag, dmg, signed, commit] = process.argv.slice(2);
  if (tag === '--check-config') configuration();
  else await publish(tag, dmg, signed, commit);
} catch (error) {
  console.error(error.message);
  process.exitCode = 1;
}
