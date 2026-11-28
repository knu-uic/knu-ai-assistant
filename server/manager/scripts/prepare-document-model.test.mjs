import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {validatePreparedDocumentModel} from './prepare-document-model.mjs';

test('a required built-in model cannot be omitted, truncated, or linked outside its installer',async t=>{
  const root=await fs.mkdtemp(path.join(os.tmpdir(),'document-model-artifact-'));t.after(()=>fs.rm(root,{recursive:true,force:true}));
  const model={model:'pinned-model',revision:'pinned-revision',path:'models/mineru/pinned-revision'};
  await assert.rejects(validatePreparedDocumentModel(root,model),/ENOENT/);
  const folder=path.join(root,model.path);await fs.mkdir(folder,{recursive:true});
  const files={};
  for(const name of ['config.json','model.safetensors','tokenizer.json','chat_template.jinja']){
    await fs.writeFile(path.join(folder,name),'test');files[name]={bytes:4,sha256:'a'.repeat(64)};
  }
  await fs.writeFile(path.join(folder,'model-manifest.json'),JSON.stringify({...model,schemaVersion:1,files}));
  assert.equal((await validatePreparedDocumentModel(root,model)).revision,model.revision);
  await fs.writeFile(path.join(folder,'model.safetensors'),'x');
  await assert.rejects(validatePreparedDocumentModel(root,model),/incomplete/);
  await assert.rejects(validatePreparedDocumentModel(root,{...model,path:'../outside'}),/invalid/);
});
