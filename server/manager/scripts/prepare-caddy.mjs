// Build-time only. Installed managers never download executable code.
import fs from 'node:fs/promises';
import path from 'node:path';
import os from 'node:os';
import { createHash } from 'node:crypto';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { fileURLToPath } from 'node:url';

const exec = promisify(execFile);
export const CADDY_VERSION = '2.11.9';
export const archives = {
  'darwin-arm64': ['mac_arm64.tar.gz', 'd075afc620376679a77b453399bf7ada264cab3280b2833e4ed1372abc0c1c13'],
  'darwin-x64': ['mac_amd64.tar.gz', '22af256a2cc45606f6bfa8786cd89130529331319665926f4e972234a658fb30'],
  'win32-x64': ['windows_amd64.zip', 'ad93112d335ee687100c4c9f11bced16ca590377976b7fe7883882b9e797e472'],
  'linux-x64': ['linux_amd64.tar.gz', '5b8cb7faf8726a2028ad96a66e54e6e81e8f361bc6175e5d22bbd997cc5177fb'],
  'linux-arm64': ['linux_arm64.tar.gz', '5e377cff994fc9362a6fcf695c53f226cfca3a3ef85bd3a3687cf252d6310165'],
};
const sha = bytes => createHash('sha256').update(bytes).digest('hex');
export async function prepareCaddy({ destination, cacheRoot, platform = process.platform, arch = process.arch, fetchImpl = fetch, asset } = {}) {
  const release = asset || archives[`${platform}-${arch}`];
  if (!release) throw new Error(`Unsupported Caddy platform: ${platform}-${arch}`);
  const [suffix, digest] = release;
  if (!/^[a-z0-9_]+\.(tar\.gz|zip)$/.test(suffix) || !/^[a-f0-9]{64}$/.test(digest)) throw new Error('Invalid pinned Caddy archive');
  const filename = `caddy_${CADDY_VERSION}_${suffix}`;
  const cached = path.join(cacheRoot, filename);
  await fs.mkdir(cacheRoot, { recursive: true });
  let bytes;
  try { bytes = await fs.readFile(cached); } catch (e) { if (e.code !== 'ENOENT') throw e; }
  if (bytes && sha(bytes) !== digest) { await fs.rm(cached); bytes = null; }
  if (!bytes) {
    const response = await fetchImpl(`https://github.com/caddyserver/caddy/releases/download/v${CADDY_VERSION}/${filename}`, { signal: AbortSignal.timeout(120000) });
    if (!response.ok) throw new Error(`Caddy download failed: ${response.status}`);
    bytes = Buffer.from(await response.arrayBuffer());
    if (sha(bytes) !== digest) throw new Error('Caddy SHA-256 mismatch');
    const temporary = `${cached}.${process.pid}.tmp`;
    await fs.writeFile(temporary, bytes);
    await fs.rename(temporary, cached);
  }
  const staging = await fs.mkdtemp(path.join(os.tmpdir(), 'knu-caddy-stage-'));
  try {
    // Read only named members; never unpack the archive's arbitrary paths.
    const executable = platform === 'win32' ? 'caddy.exe' : 'caddy';
    await exec('tar', [suffix.endsWith('.zip') ? '-xf' : '-xzf', cached, '-C', staging, executable, 'LICENSE']);
    await fs.chmod(path.join(staging, executable), 0o755);
    if (platform === process.platform && arch === process.arch) {
      const { stdout } = await exec(path.join(staging, executable), ['version']);
      if (!stdout.startsWith(`v${CADDY_VERSION} `) && stdout.trim() !== `v${CADDY_VERSION}`) throw new Error('Unexpected Caddy executable version');
    }
    await fs.mkdir(destination, { recursive: true });
    await fs.copyFile(path.join(staging, executable), path.join(destination, executable));
    await fs.chmod(path.join(destination, executable), 0o755);
    await fs.copyFile(path.join(staging, 'LICENSE'), path.join(destination, 'LICENSE'));
    await fs.writeFile(path.join(destination, 'release.json'), JSON.stringify({ version: CADDY_VERSION, platform, arch, archive: filename, sha256: digest }, null, 2)+'\n');
    return { version: CADDY_VERSION, binary: path.join(destination, executable) };
  } finally { await fs.rm(staging, { recursive: true, force: true }); }
}
if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
  const result = await prepareCaddy({ destination: path.join(root, 'runtime/caddy'), cacheRoot: path.join(root, '.dev/caddy-cache') });
  console.log(`[caddy] staged ${result.version}: ${result.binary}`);
}
