import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { createHash } from 'node:crypto';
import { archives, CADDY_VERSION, prepareCaddy } from './prepare-caddy.mjs';
const exec = promisify(execFile);

test('every supported archive is pinned; unsupported targets fail before fetching', async()=>{
  for(const [,hash] of Object.values(archives)) assert.match(hash,/^[a-f0-9]{64}$/);
  await assert.rejects(prepareCaddy({platform:'unknown',arch:'unknown',fetchImpl:()=>assert.fail('network')}),/Unsupported/);
});
test('rejects a tampered download without installing an executable', async()=>{
  const root=await fs.mkdtemp(path.join(os.tmpdir(),'knu-caddy-invalid-'));
  try{
    await assert.rejects(prepareCaddy({destination:path.join(root,'installed'),cacheRoot:path.join(root,'cache'),asset:['mac_arm64.tar.gz','0'.repeat(64)],fetchImpl:async()=>new Response('tampered')}),/SHA-256 mismatch/);
    await assert.rejects(fs.access(path.join(root,'installed')));
  }finally{await fs.rm(root,{recursive:true,force:true});}
});
test('packages binary and license, and rebuilds offline from a verified cache', {skip:process.platform==='win32'}, async()=>{
  const root=await fs.mkdtemp(path.join(os.tmpdir(),'knu-caddy-package-'));
  try{
    const source=path.join(root,'source');await fs.mkdir(source);
    await fs.writeFile(path.join(source,'caddy'),`#!/bin/sh\necho 'v${CADDY_VERSION} fixture'\n`,{mode:0o755});
    await fs.writeFile(path.join(source,'LICENSE'),'Apache License fixture');
    const archive=path.join(root,'fixture.tar.gz');await exec('tar',['-czf',archive,'-C',source,'caddy','LICENSE']);
    const bytes=await fs.readFile(archive);const digest=createHash('sha256').update(bytes).digest('hex');
    const args={destination:path.join(root,'installed'),cacheRoot:path.join(root,'cache'),asset:['mac_arm64.tar.gz',digest]};
    await prepareCaddy({...args,fetchImpl:async()=>new Response(bytes)});
    assert.equal(await fs.readFile(path.join(args.destination,'LICENSE'),'utf8'),'Apache License fixture');
    assert.equal(JSON.parse(await fs.readFile(path.join(args.destination,'release.json'))).sha256,digest);
    await fs.rm(args.destination,{recursive:true});
    await prepareCaddy({...args,fetchImpl:()=>assert.fail('offline build fetched network')});
    assert.ok((await fs.stat(path.join(args.destination,'caddy'))).mode&0o111);
  }finally{await fs.rm(root,{recursive:true,force:true});}
});
