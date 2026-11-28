import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import {createHash} from 'node:crypto';
const root=new URL('../shared/model-providers/',import.meta.url);
test('the provider field binding, worker, settings adapters and native bridge match their manifest',async()=>{
  const manifest=JSON.parse(await fs.readFile(new URL('manifest.json',root),'utf8'));
  for(const name of ['runtime.mjs','installation.mjs','providers.ts','providers.css','connections.ts','native.rs','settings.mjs','settings.d.mts']){
    const bytes=await fs.readFile(new URL(name,root));
    assert.equal(createHash('sha256').update(bytes).digest('hex'),manifest.files[name],name);
  }
});
