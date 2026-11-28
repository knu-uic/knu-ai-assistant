import fs from 'node:fs/promises';
import path from 'node:path';
import {createHash,randomUUID} from 'node:crypto';

export const digest=value=>createHash('sha256').update(typeof value==='string'?value:JSON.stringify(value)).digest('hex');

async function publish(file,raw,immutable=false){
  const directory=path.dirname(file);await fs.mkdir(directory,{recursive:true,mode:0o700});
  const temporary=path.join(directory,`.write-${randomUUID()}`);
  const handle=await fs.open(temporary,'wx',0o600);
  let failure;
  try{await handle.writeFile(raw);await handle.sync();}
  catch(error){failure=error;}
  finally{await handle.close();}
  if(failure){await fs.rm(temporary,{force:true});throw failure;}
  try{if(immutable)await fs.link(temporary,file);else await fs.rename(temporary,file);}
  finally{await fs.rm(temporary,{force:true});}
  if(process.platform!=='win32'){
    const folder=await fs.open(directory,'r');try{await folder.sync();}finally{await folder.close();}
  }
}

export class SessionStore {
  constructor(root){this.root=path.resolve(root);}
  async lock(){
    await fs.mkdir(this.root,{recursive:true,mode:0o700});
    const file=path.join(this.root,'turn.lock');
    try{
      this.lockFile=await fs.open(file,'wx',0o600);
      await this.lockFile.writeFile(JSON.stringify({pid:process.pid}));
    }catch(error){
      if(error.code!=='EEXIST')throw error;
      let owner;try{owner=JSON.parse(await fs.readFile(file,'utf8'));}catch{}
      if(owner?.pid){
        try{process.kill(owner.pid,0);}catch(cause){
          if(cause.code==='ESRCH'){await fs.unlink(file);return this.lock();}
        }
      }
      throw Object.assign(Error('This conversation already has an active operation'),{status:409});
    }
  }
  async unlock(){if(this.lockFile){await this.lockFile.close();this.lockFile=null;await fs.unlink(path.join(this.root,'turn.lock'));}}
  async open(){
    await fs.mkdir(this.root,{recursive:true,mode:0o700});
    await fs.mkdir(path.join(this.root,'originals'),{recursive:true,mode:0o700});
    await fs.mkdir(path.join(this.root,'snapshots'),{recursive:true,mode:0o700});
    try{return JSON.parse(await fs.readFile(path.join(this.root,'state.json'),'utf8'));}
    catch(error){if(error.code!=='ENOENT')throw error;return {version:1,id:randomUUID(),messages:[],summary:'',originals:[],revision:0,status:'idle'};}
  }
  async save(state){
    const next={...state,revision:state.revision+1,updatedAt:new Date().toISOString()};
    await publish(path.join(this.root,'state.json'),JSON.stringify(next));Object.assign(state,next);
  }
  async snapshot(state){
    const id=randomUUID();
    await publish(path.join(this.root,'snapshots',id+'.json'),JSON.stringify(state),true);
    return id;
  }
  async restore(id){
    if(!/^[a-f\d-]{36}$/.test(id))throw Error('Invalid snapshot ID');
    const state=JSON.parse(await fs.readFile(path.join(this.root,'snapshots',id+'.json'),'utf8'));
    await this.save(state);return state;
  }
  async archive(value,metadata={}){
    const raw=JSON.stringify(value);const ref=digest(raw);
    try{await publish(path.join(this.root,'originals',ref+'.json'),raw,true);}
    catch(error){if(error.code!=='EEXIST')throw error;await this.original(ref);}
    return {ref,sha256:ref,characters:raw.length,...metadata};
  }
  async original(ref){
    if(!/^[a-f\d]{64}$/.test(ref))throw Error('Invalid source reference');
    const raw=await fs.readFile(path.join(this.root,'originals',ref+'.json'),'utf8');
    if(digest(raw)!==ref)throw Error('Archived source hash mismatch');
    return JSON.parse(raw);
  }
  async recall(args,maxChars){
    const value=await this.original(args.ref);
    const fields=[];
    function inspect(item,segments=[]){
      if(fields.length>=256||segments.length>=64)return;
      if(typeof item==='string')fields.push({path:segments,characters:item.length});
      else if(item&&typeof item==='object')for(const key of Object.keys(item))inspect(item[key],[...segments,key]);
    }
    if(args.operation==='inspect'){
      inspect(value);return {source_ref:args.ref,fields:fields.sort((a,b)=>b.characters-a.characters).slice(0,30)};
    }
    let selected=value;
    for(const key of args.path || []){
      if(!selected||typeof selected!=='object'||!Object.hasOwn(selected,key))throw Error('Unknown archived field');
      selected=selected[key];
    }
    const text=typeof selected==='string'?selected:JSON.stringify(selected,null,2);
    const offset=Number(args.offset || 0);
    if(!Number.isSafeInteger(offset)||offset<0||offset>text.length)throw Error('Invalid original offset');
    const limit=Math.min(maxChars,Number(args.max_chars)||maxChars);
    if(!Number.isSafeInteger(limit)||limit<1)throw Error('Invalid original read limit');
    const end=Math.min(text.length,offset+limit);
    return {source_ref:args.ref,path:args.path || [],offset,text:text.slice(offset,end),total_chars:text.length,
      next_offset:end<text.length?end:null,complete:end===text.length};
  }
  async find(records,args,maxChars){
    const cursor=args.cursor ?? 0,limit=Math.min(args.limit ?? 10,20,Math.max(1,Math.floor(maxChars/240)));
    if(!Number.isSafeInteger(cursor)||cursor<0||!Number.isSafeInteger(limit)||limit<1)throw Error('Invalid source cursor or limit');
    if(args.operation==='search'&&(typeof args.query!=='string'||!args.query.length))throw Error('A literal search query is required');
    const readable=records.filter(r=>r.recallable!==false);
    const matches=[];let end=cursor,remaining=maxChars;
    while(end<readable.length&&end<cursor+40&&matches.length<limit){
      const record=readable[end++];
      if(args.tool&&record.tool!==args.tool||args.role&&record.role!==args.role)continue;
      if(args.operation==='list')matches.push({ref:record.ref,tool:record.tool,role:record.role,characters:record.characters});
      else{
        const value=await this.original(record.ref);
        const visit=(item,segments=[])=>{
          if(remaining<=0||matches.length>=limit||segments.length>64)return;
          if(typeof item==='string'){
            const offset=item.indexOf(args.query);
            if(offset>=0){const start=Math.max(0,offset-80),text=item.slice(start,Math.min(item.length,start+Math.min(remaining,320)));
              matches.push({ref:record.ref,tool:record.tool,role:record.role,path:segments,offset:start,text});remaining-=text.length;}
          }else if(item&&typeof item==='object'&&item.type!=='image'&&item.type!=='image_url'){
            for(const [key,child]of Object.entries(item))if(!['reasoning_content','_responseItems'].includes(key))visit(child,[...segments,key]);
          }
        };visit(value);
      }
      if(remaining<=0)break;
    }
    return {matches,next_cursor:end<readable.length?end:null,scanned:end-cursor,total_sources:readable.length};
  }
  notePath(key){
    if(typeof key!=='string'||!/^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,79}$/.test(key)||key==='..')throw Error('Invalid note key');
    return path.join(this.root,'notes',key+'.json');
  }
  async notes(args,maxChars){
    if(args.operation==='note_list'){
      let files;try{files=await fs.readdir(path.join(this.root,'notes'));}catch(e){if(e.code==='ENOENT')return {keys:[],next_cursor:null};throw e;}
      const keys=files.filter(n=>!n.startsWith('.')&&n.endsWith('.json')).sort().map(n=>n.slice(0,-5));
      const offset=args.cursor ?? 0;if(!Number.isSafeInteger(offset)||offset<0)throw Error('Invalid note cursor');
      return {keys:keys.slice(offset,offset+20),next_cursor:offset+20<keys.length?offset+20:null};
    }
    const file=this.notePath(args.key);
    if(args.operation==='note_write'){
      if(typeof args.text!=='string'||Buffer.byteLength(args.text)>65536)throw Error('A note must contain at most65536 UTF-8 bytes');
      await publish(file,JSON.stringify({text:args.text}));return {key:args.key,characters:args.text.length,saved:true};
    }
    let value;try{value=JSON.parse(await fs.readFile(file,'utf8'));}catch(e){if(e.code==='ENOENT')return {key:args.key,exists:false};throw e;}
    const offset=args.offset ?? 0;if(!Number.isSafeInteger(offset)||offset<0||offset>value.text.length)throw Error('Invalid note offset');
    const end=Math.min(value.text.length,offset+maxChars);
    return {key:args.key,text:value.text.slice(offset,end),next_offset:end<value.text.length?end:null,total_chars:value.text.length};
  }
}
