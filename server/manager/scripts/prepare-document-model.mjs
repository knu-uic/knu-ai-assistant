import {spawn} from 'node:child_process';
import path from 'node:path';
import fs from 'node:fs/promises';

export async function validatePreparedDocumentModel(runtimeRoot,model){
  const root=path.resolve(runtimeRoot),relative=model?.path;
  if(typeof relative!=='string'||!relative||path.isAbsolute(relative)||relative.split(/[\\/]/).includes('..'))throw Error('Bundled MinerU model path is invalid.');
  const directory=path.resolve(root,relative);
  if(!path.relative(root,directory)||path.relative(root,directory).startsWith('..'))throw Error('Bundled MinerU model must stay inside the runtime.');
  const manifest=JSON.parse(await fs.readFile(path.join(directory,'model-manifest.json'),'utf8'));
  if(manifest.schemaVersion!==1||manifest.model!==model.model||manifest.revision!==model.revision)throw Error('Bundled MinerU model identity does not match the runtime.');
  for(const name of ['config.json','model.safetensors','tokenizer.json','chat_template.jinja'])if(!manifest.files?.[name])throw Error('Bundled MinerU model is incomplete: '+name);
  for(const [name,record]of Object.entries(manifest.files)){
    if(path.basename(name)!==name||name.includes('\\')||name==='..'||!/^[a-f0-9]{64}$/.test(record.sha256))throw Error('Bundled MinerU model manifest is invalid.');
    const file=await fs.lstat(path.join(directory,name));
    if(!file.isFile()||file.isSymbolicLink()||file.size!==record.bytes||file.size<=0)throw Error('Bundled MinerU model is incomplete: '+name);
  }
  return manifest;
}

// Shared build helper: no inference/model loading, and no global pip installs.
export async function prepareDocumentModel({python,runtime,modelRoot}){
  const args=['-B',path.resolve(runtime),'--check-runtime',...(modelRoot?['--prepare-model',path.resolve(modelRoot)]:['--prepare-model-cache'])];
  console.log('[document-model] Preparing bundled MinerU Pro weights…');
  const result=await new Promise((resolve,reject)=>{
    const child=spawn(python,args,{stdio:['ignore','pipe','inherit'],env:{...process.env,PYTHONDONTWRITEBYTECODE:'1'}});
    let output='';child.stdout.on('data',chunk=>output+=chunk);
    child.once('error',reject);child.once('close',code=>{
      if(code!==0){reject(Error(`MinerU model preparation failed (${code}); installer is incomplete.`));return;}
      try{resolve(JSON.parse(output.trim().split(/\r?\n/).at(-1)));}catch(error){reject(Error('MinerU model preparation returned invalid metadata: '+error.message));}
    });
  });
  console.log('[document-model] MinerU Pro weights ready.');return result;
}
