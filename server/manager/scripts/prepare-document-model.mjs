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
