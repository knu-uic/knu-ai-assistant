// macOS first-launch audit: isolated data, no installed Caddy/Python or setup command.
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { spawn, execFile } from 'node:child_process';
import { promisify } from 'node:util';
const exec = promisify(execFile);
if (process.platform !== 'darwin' || !process.argv[2]) throw new Error('Pass the built macOS .app path');
const app = path.resolve(process.argv[2]);
const caddy = path.join(app, 'Contents/Resources/runtime/caddy/caddy');
const license = await fs.readFile(path.join(path.dirname(caddy), 'LICENSE'), 'utf8');
if (!license.includes('Apache License') || !license.includes('Version 2.0')) throw new Error('Bundled Caddy license missing');
const { stdout: version } = await exec(caddy, ['version']);
const data = await fs.mkdtemp(path.join(os.tmpdir(), 'knu-bundled-first-launch-'));
const env = { ...process.env, PATH: '/usr/bin:/bin:/usr/sbin:/sbin', KNU_DATA_ROOT: data, KNU_SERVER_ROOT: path.join(data,'no-source-checkout') };
for (const key of ['KNU_EMBEDDED_RUNTIME_ROOT','KNU_PYTHON_PATH','KNU_LEGACY_DEV']) delete env[key];
const child = spawn(path.join(app,'Contents/MacOS/knu-server-manager'), [], { cwd: data, env, stdio: ['ignore','ignore','ignore'] });
let spawnError;
child.on('error',error=>{spawnError=error;});
try {
  let config;
  for(let i=0;i<200;i++) {
    if(spawnError) throw spawnError;
    if(child.exitCode!==null) throw new Error(`Manager exited before initialization: ${child.exitCode}`);
    try {config=JSON.parse(await fs.readFile(path.join(data,'config/gateway.json'),'utf8'));break;}
    catch(error){if(error.code!=='ENOENT')throw error;}
    await new Promise(resolve=>setTimeout(resolve,100));
  }
  if(!config)throw new Error('First-launch configuration timed out');
  if(config.binaryPath!==caddy || !config.autoHosts || !config.internalTls || config.httpsPort!==8443 || !config.hosts.length)throw new Error('Invalid automatic gateway configuration');
  const {stdout: imports}=await exec(path.join(app,'Contents/Resources/runtime/knu/.knu-runtime/bin/python'),['-B','-c','import fastapi, mineru_vl_utils, pymupdf4llm; print("bundled-python-ok")'],{env});
  console.log(JSON.stringify({app,caddyVersion:version.trim(),license:'Apache-2.0 included',freshFirstLaunch:true,downloadOrPrepareCommand:false,externalCaddyOnPath:false,externalSourceCheckout:false,hosts:config.hosts,httpsPort:config.httpsPort,bundledPython:imports.trim()},null,2));
} finally {
  child.kill('SIGTERM');
  for(let i=0;i<50 && child.exitCode===null && child.signalCode===null;i++)await new Promise(resolve=>setTimeout(resolve,100));
  if(child.exitCode===null && child.signalCode===null)child.kill('SIGKILL');
  await fs.rm(data,{recursive:true,force:true});
}
