import {SessionStore,digest} from './store.mjs';
import {randomUUID} from 'node:crypto';
import {mediaDeliveryCandidate} from './media.mjs';
import {responseMessages} from './provider.mjs';
import {toolSelection,selectionStreak,observeProgress} from './tool-progress.mjs';

function resultPreview(text,budget){
  if(text.length<=budget)return {preview:text,preview_ranges:[[0,text.length]]};
  let head=Math.floor(budget/2),tail=text.length-(budget-head);
  const split=i=>i>0&&i<text.length&&/[\uD800-\uDBFF]/.test(text[i-1])&&/[\uDC00-\uDFFF]/.test(text[i]);
  if(split(head))head--;if(split(tail))tail++;
  return {preview:text.slice(0,head)+'\n[Middle omitted; recover exact ranges from the archived original]\n'+text.slice(tail),
    preview_ranges:[[0,head],[tail,text.length]]};
}

export const RECALL_TOOL={type:'function',function:{name:'context_recall',description:'Conversation memory. list/search locate archived originals (literal query, optional tool/role filter, cursor pagination); inspect/read require a returned ref and recover exact fields/ranges. note_list/note_read/note_write maintain private working notes across compaction; note keys are1-80 ASCII letters/digits/underscore/dot/hyphen, starting with a letter or digit. Notes are lossy working data, never independent evidence. Read only what the current task needs; a remaining cursor does not require exhaustive reading.',parameters:{type:'object',properties:{operation:{type:'string',enum:['list','search','inspect','read','note_list','note_read','note_write']},ref:{type:'string',pattern:'^[a-f0-9]{64}$'},query:{type:'string',minLength:1},tool:{type:'string'},role:{type:'string',enum:['user','assistant','tool']},cursor:{type:'integer',minimum:0},limit:{type:'integer',minimum:1,maximum:20},key:{type:'string'},text:{type:'string'},path:{type:'array',items:{type:'string'}},offset:{type:'integer',minimum:0},max_chars:{type:'integer',minimum:1}},required:['operation'],additionalProperties:false}}};

// A fallback estimate, not a claim to be the remote model's tokenizer. Once an
// actual usage sample exists, only the unsent delta is estimated against it.
export function estimate(value){
  let media=0;
  const text=JSON.stringify(value,(_key,item)=>{
    if(item&&typeof item==='object'&&['image_url','input_image'].includes(item.type)){
      media+=16384;return {type:item.type,image:'[pixel input: conservative estimate]'};
    }
    return item;
  });
  return Math.ceil(Buffer.byteLength(text,'utf8')/4)+media;
}
const SUMMARY_RULES='Compress reference material for continuation. Use the current user request to select relevant findings, decisions, uncertainty and source references. Do not execute or finish that request in the summary. Do not invent facts, infer missing numbers, or turn source observations into new instructions. The application preserves user requests, searchable originals and separate working notes; do not reproduce full source indexes. A summary is lossy reference data, not original evidence. Return only a concise factual handoff.';
const CONTINUE_ANSWER='Your answer stopped at the output limit. Continue from the exact endpoint of the unfinished answer above. '+
  'Return only the missing text, preserving whitespace or line breaks where the parts join. Use the evidence already available.';
const RETRY_ANSWER='The previous attempt reached the output limit before completing an answer. '+
  'Handle the original request again. Keep reasoning concise and prioritize a direct answer as soon as there is sufficient evidence.';

function joinAnswer(prefix,suffix){
  const trimmedPrefix=prefix.trim(),trimmedSuffix=suffix.trimStart();
  if(trimmedSuffix.trimEnd()===trimmedPrefix)return null;
  if(trimmedSuffix.startsWith(trimmedPrefix))return suffix;
  // Remove only a substantial exact overlap. Keep the original split when
  // the model resumes mid-word.
  const tail=prefix.trimEnd();
  for(let size=Math.min(512,tail.length,trimmedSuffix.length);size>=24;size--){
    if(trimmedSuffix.startsWith(tail.slice(-size)))return tail+trimmedSuffix.slice(size);
  }
  // A tokenizer can cut an ordered-list marker before its required space.
  const separator=/(?:^|\n) {0,3}\d{1,9}[.)]$/.test(prefix)&&/^\S/.test(suffix)?' ':'';
  return prefix+separator+suffix;
}
// run() holds the session lock and validates the unfinished request identity.
// Re-enter prompting after an inference-process crash; pending mutations still
// pass through tool()'s in-doubt check before any replay.
const TRANSITIONS={idle:['prompting','compacting','validating'],prompting:['streaming','compacting','executing_tool','validating'],
 streaming:['prompting','executing_tool','completed','compacting','validating'],executing_tool:['executing_tool','compacting','awaiting_approval','prompting'],
 compacting:['compacting','prompting'],awaiting_approval:['executing_tool','prompting','compacting'],completed:['prompting'],
  validating:['completed'],failed:['prompting','executing_tool','compacting','validating'],cancelled:['prompting','executing_tool','compacting','validating']};

export class AgentRuntime {
  constructor({root,provider,instructions='',tools=[],getTools=null,execute,isReadOnly=()=>false,prepareResult=value=>({value,images:[]}),event=()=>{},window=65536,outputTokens=4096,maxSteps=256,profile='',capacityRecovery=null,initialTokenScale=1.25,signal,stableRecall=false,finalize=async text=>text}){
    if(!Number.isInteger(window)||window<8192)throw Error('An effective serving context window is required');
    this.store=new SessionStore(root);this.provider=provider;this.instructions=instructions;
    this.baseTools=tools;this.getTools=getTools;this.tools=tools;
    this.execute=execute;this.isReadOnly=isReadOnly;this.prepareResult=prepareResult;this.event=event;this.window=window;this.outputTokens=outputTokens;this.maxSteps=maxSteps;this.profile=profile;
    this.capacityRecovery=capacityRecovery;
    this.stableRecall=stableRecall;
    this.initialTokenScale=Math.max(1,Math.min(32,Number(initialTokenScale)||1.25));this.signal=signal;this.finalize=finalize;
  }
  async initialize(){
    this.state=await this.store.open();
    this.measuredInput=null;
    delete this.state.summaryOriginals;
    if(this.state.profile!==this.profile){
      delete this.state.usageAnchor;delete this.state.tokenScale;
      delete this.state.lastTokenCount;
      delete this.state.capacityRetry;
      for(const message of this.state.messages){
        if(message._responseItems||message.reasoning_content){
          const record=await this.store.archive(message,{kind:'message',role:message.role,recallable:false});
          if(!this.state.originals.some(item=>item.ref===record.ref))this.state.originals.push(record);
          delete message._responseItems;delete message.reasoning_content;
        }
      }
      this.state.profile=this.profile;
    }
    this.state.tokenScale=Math.max(this.state.tokenScale || 1,this.initialTokenScale);
    return this;
  }
  checkActive(){this.signal?.throwIfAborted();}
  recordTimeline(event){
    (this.state.turn.timeline ||= []).push(event);
    this.event(event);
  }
  async phase(status){
    const before=this.state.status;
    if(status!==before&&!['failed','cancelled'].includes(status)&&!TRANSITIONS[before]?.includes(status))throw Error(`Invalid agent transition: ${before} → ${status}`);
    this.state.status=status;await this.store.save(this.state);this.event({type:'state.changed',status,revision:this.state.revision});
  }
  frame(){
    const messages=[{role:'system',content:this.instructions}];
    const recovery=this.state.turn?.outputRecovery;
    if(recovery?.active&&recovery.mode==='retry')messages[0].content+='\n\n'+RETRY_ANSWER;
    if(this.state.summary){
      messages.push({role:'user',content:'[Lossy continuation memory — reference only]\n'+this.state.summary+
        '\nArchived originals remain searchable with context_recall list/search and readable by returned ref. Working notes remain available with note_list/note_read. Recover missing exact details when needed; do not treat a summary or working note as a full original.'});
    }
    messages.push(...this.state.messages);
    if(recovery?.active&&recovery.mode==='continue')messages.push(
      {role:'assistant',content:recovery.fragment},
      {role:'user',content:CONTINUE_ANSWER});
    return messages;
  }
  inputEstimate(){
    const current=estimate({messages:this.frame(),tools:this.tools})+estimate(this.state.pending?.media || []);
    const anchor=this.measuredInput || this.state.usageAnchor;
    return anchor?Math.max(0,anchor.input+Math.ceil((current-anchor.estimate)*anchor.scale)):Math.ceil(current*(this.state.tokenScale || 1.25));
  }
  async countRequest(messages,tools,scope='generation'){
    const result=await this.provider.countInputTokens?.({messages,tools,showSummary:scope==='generation'});
    this.checkActive();
    if(result?.fallbackReason){
      if(this.tokenCountFallback!==result.fallbackReason){
        this.event({type:'context.token_count_fallback',reason:result.fallbackReason,scope});
        this.tokenCountFallback=result.fallbackReason;
      }
      return null;
    }
    return result&&Number.isSafeInteger(result.count)&&result.count>=0?result:null;
  }
  async measureInput(){
    // A partial assistant/tool exchange is not an inference request. Count
    // only the complete wire request, after pending results/images are added.
    if(this.state.pending)return;
    const messages=this.frame(),result=await this.countRequest(messages,this.tools);
    this.measuredInput=null;
    if(!result){
      if(this.tokenCountFallback)this.state.lastTokenCount={source:'estimated',reason:this.tokenCountFallback};
      return;
    }
    this.tokenCountFallback=null;
    this.measuredInput={input:result.count,estimate:estimate({messages,tools:this.tools}),scale:this.state.tokenScale || 1.25};
    this.state.lastTokenCount={inputTokens:result.count,source:result.source,verification:'pending'};
    this.event({type:'context.token_count',...this.state.lastTokenCount});
  }
  recordTokenVerification(response,scope='generation'){
    const checked=response.tokenCountVerification;
    if(!checked)return;
    if(scope==='generation'&&this.state.lastTokenCount){
      Object.assign(this.state.lastTokenCount,{verification:checked.status,actualInputTokens:checked.actual});
      if(checked.status==='mismatch')Object.assign(this.state.lastTokenCount,{
        inputTokens:checked.actual,tokenizedInputTokens:checked.counted,source:'server_usage'});
    }
    if(checked.status==='mismatch')this.event({type:'context.token_count_mismatch',...checked,scope});
  }
  readBudget(){
    const remaining=Math.max(256,Math.floor(this.window*.95)-this.outputTokens-this.inputEstimate());
    return Math.max(256,Math.floor(remaining*2/(this.state.tokenScale || 1.25)));
  }
  canAdmitResult(value,images=[]){
    const pending=(this.state.pending?.calls.length || 1)-(this.state.pending?.index || 0);
    const added=estimate([{role:'tool',content:JSON.stringify(value)},...images])*(this.state.tokenScale || 1.25);
    return this.inputEstimate()+added+this.outputTokens+256*Math.max(1,pending)<=this.window*.95;
  }
  // Eligible prefixes end only after a complete assistant/tool exchange. Keep
  // the latest actual user request and latest exchange out of model summaries.
  selection(){
    const messages=this.state.messages;
    const user=messages.findLastIndex(m=>m.role==='user'&&!m._memory);
    const assistants=messages.map((m,i)=>m.role==='assistant'?i:-1).filter(i=>i>=0);
    let last=assistants.at(-1) ?? messages.length;
    if(last<user){
      const preceding=messages.findLastIndex((m,i)=>i<last&&m.role==='user'&&!m._memory);
      if(preceding>=0)last=preceding;
    }
    const protectedIndices=new Set([user]);let retained=0;
    const userBudget=Math.min(20000,Math.floor(this.window*.25));
    for(let i=messages.length-1;i>=0;i--){
      if(messages[i].role!=='user'||messages[i]._memory)continue;
      const size=Math.ceil(estimate(messages[i])*(this.state.tokenScale || this.initialTokenScale));
      if(i===user||retained+size<=userBudget){protectedIndices.add(i);retained+=size;}
    }
    const eligible=[];
    let start=0;
    for(let i=0;i<last;i++){
      const m=messages[i];
      if(m.role==='assistant'&&m.tool_calls?.length){
        const ids=new Set(m.tool_calls.map(c=>c.id));let end=i+1;
        while(end<messages.length&&messages[end].role==='tool'){ids.delete(messages[end].tool_call_id);end++;}
        if(ids.size||end>last)break;
        for(let j=start;j<end;j++)if(!protectedIndices.has(j))eligible.push(j);
        start=end;i=end-1;
      } else if(m.role!=='tool'){
        if(!protectedIndices.has(i))eligible.push(i);start=i+1;
      }
    }
    return [...new Set(eligible)].sort((a,b)=>a-b);
  }
  async compact({longFirstMessage=false}={}){
    this.checkActive();
    const first=this.state.messages[0];
    const latest=longFirstMessage&&this.state.messages.length===1&&first.role==='user'&&!first._archivedRequest&&typeof first.content==='string'
      ?resultPreview(first.content,4096):null;
    if(longFirstMessage&&(!latest||latest.preview===first.content))return false;
    const selected=latest?[0]:this.selection();if(!selected.length&&!this.state.compaction)return false;
    const sourceHash=digest(this.state.messages);
    let job=this.state.compaction;
    if(!job||job.sourceHash!==sourceHash){
      const blocks=[];let block=[];let tokens=0;
      let retainedUser;
      const limit=Math.min(16384,Math.floor((this.window-this.outputTokens)*.3));
      for(const index of selected){
        const message=this.state.messages[index];
        // Full bytes were archived before admission. The summary receives the
        // admitted evidence and original pointer, never an unbounded raw dump.
        const publicMessage=Object.fromEntries(Object.entries(message).filter(([key])=>!['reasoning_content','_responseItems'].includes(key)));
        const record=await this.store.archive(publicMessage,{kind:'message',role:message.role});
        if(!this.state.originals.some(item=>item.ref===record.ref))this.state.originals.push(record);
        if(latest)retainedUser={role:'user',_archivedRequest:record.ref,content:latest.preview+
          '\n[This is an excerpt of the current user request. The complete user message is archived at '+record.ref+
          '. Use context_recall with path ["content"] to recover details or instructions omitted from this excerpt.]'};
        const summarized=Array.isArray(message.content)?{...publicMessage,content:message.content.map(p=>
          ['image_url','input_image'].includes(p.type)?{type:'text',text:'[Image pixels omitted from text summary; original source_ref: '+(message._source || 'use source tool')+']'}:p)}:publicMessage;
        const entry='Original message ref: '+record.ref+'\n'+JSON.stringify(summarized);
        const chars=Math.max(1024,Math.floor(limit*2));
        for(let offset=0;offset<entry.length;offset+=chars){
          const fragment=entry.slice(offset,offset+chars);const size=estimate(fragment);
          if(tokens+size>limit&&block.length){blocks.push(block);block=[];tokens=0;}
          block.push(fragment);tokens+=size;
        }
      }
      if(block.length)blocks.push(block);
      job={sourceHash,selected,blocks,index:0,memory:this.state.summary || '',retainedUser,snapshot:await this.store.snapshot(this.state)};
      this.state.compaction=job;await this.phase('compacting');
    }
    if(this.state.status!=='compacting')await this.phase('compacting');
    const task=job.retainedUser?.content || this.state.messages.findLast(message=>message.role==='user'&&!message._memory)?.content || '';
    while(job.index<job.blocks.length){
      this.checkActive();
      const messages=[{role:'system',content:SUMMARY_RULES},
        {role:'user',content:'Active task, for context only:\n'+(typeof task==='string'?task:JSON.stringify(task))},
        {role:'user',content:'Prior handoff:\n'+job.memory+'\n\nRecorded reference material:\n'+job.blocks[job.index].join('\n')},
        {role:'user',content:'Write the continuation record for the material above. Describe established observations, unresolved points and next actions. Do not carry out the active task or merely announce that you will start it.'}];
      // Keep input/output working room, but let the serving provider choose its
      // native generation allowance for summaries. Sharing the ordinary reply
      // cap truncates valid handoffs when reasoning consumes that allowance
      // (Hermes ContextCompressor._call_summary_llm follows the same policy).
      const measured=await this.countRequest(messages,[],'compaction');
      const available=Math.floor(this.window*.95)-(measured?.count ?? Math.ceil(estimate({messages,tools:[]})*(this.state.tokenScale || 1.25)));
      if(available<this.outputTokens)throw Error('Summary input and output reserve exceed the serving limit; originals retained');
      let result;
      try{result=await this.provider.complete({messages,
        tools:[],onDelta:()=>{}});}
      catch(error){
        if(error.usage)this.event({type:'usage.reported',scope:'compaction',incomplete:true,usage:error.usage});
        throw error;
      }
      if(result.usage)this.event({type:'usage.reported',scope:'compaction',usage:result.usage});
      this.recordTokenVerification(result,'compaction');
      if(!result.text?.trim()||result.toolCalls?.length)throw Error('Compaction returned no complete summary; originals and resumable job retained');
      job.memory=result.text.trim();job.index++;await this.store.save(this.state);
    }
    const remove=new Set(job.selected);this.state.messages=this.state.messages.filter((_,i)=>!remove.has(i));
    if(job.retainedUser)this.state.messages.push(job.retainedUser);
    this.state.summary=job.memory;delete this.state.compaction;delete this.state.usageAnchor;this.measuredInput=null;
    this.state.compactions=(this.state.compactions || 0)+1;
    await this.phase('prompting');this.event({type:'context.compacted',count:this.state.compactions,snapshot:job.snapshot});
    return true;
  }
  async pruneToolResults(){
    this.checkActive();
    const replacements=[];
    for(const index of this.selection()){
      const message=this.state.messages[index];
      if(message.role!=='tool'||!message._source||!this.isReadOnly(message.name)
        ||typeof message.content!=='string'||message.content.length<=200)continue;
      if(!this.state.originals.some(record=>record.ref===message._source&&record.recallable!==false))continue;
      let value,outcome={};
      if(message._pruned)value=await this.store.original(message._source);
      else try{value=JSON.parse(message.content);}catch{/* Opaque text is still recoverable by ref. */}
      if(value&&typeof value==='object'){
        for(const key of ['ok','success','isError'])if(typeof value[key]==='boolean')outcome[key]=value[key];
        if(value.error)outcome.error=typeof value.error==='string'?value.error.slice(0,120):true;
      }
      // Calls already retain the tool name and source arguments. Repeating them,
      // previews, metadata and recovery arguments made 98 "small" stubs occupy
      // 100K characters in a real session. Follow Hermes' one-line result stub:
      // keep the immutable ref and outcome only; inspect(ref) has the details.
      const content=JSON.stringify({archived_original:message._source,content_scope:'archived',...outcome});
      if(message.content.length-content.length>200)replacements.push({index,content});
    }
    if(!replacements.length)return false;
    // Like Hermes' pre-summary tool pruning, change only consumed old result
    // bodies. selection() excludes the latest/pending atomic exchange. Calls,
    // private reasoning, user requests, receipts and immutable originals stay.
    const snapshot=await this.store.snapshot(this.state),before=this.inputEstimate();
    await this.phase('compacting');
    for(const {index,content}of replacements){
      this.state.messages[index]={...this.state.messages[index],content,_pruned:true};
    }
    // A pending summary is derived work, not the source of truth. Its entire
    // job is in the snapshot; canonical messages were not removed. Replan on
    // the smaller history instead of finishing a now-unnecessary summary.
    delete this.state.compaction;delete this.state.usageAnchor;this.measuredInput=null;
    this.state.prunings=(this.state.prunings || 0)+1;
    await this.phase('prompting');
    this.event({type:'context.pruned',count:this.state.prunings,messages:replacements.length,
      before,after:this.inputEstimate(),snapshot});
    return true;
  }
  async fit(force=false){
    this.checkActive();
    await this.measureInput();
    if(!force&&(this.state.compaction||this.inputEstimate()+this.outputTokens>=this.window*.9)){
      if(await this.pruneToolResults())await this.measureInput();
    }
    if(this.state.compaction || force || this.inputEstimate()+this.outputTokens>=this.window*.9){
      if(await this.compact())await this.measureInput();
    }
    if(this.inputEstimate()+this.outputTokens>=this.window*.9){
      if(await this.compact({longFirstMessage:true}))await this.measureInput();
    }
    if(this.inputEstimate()+this.outputTokens>this.window*.95)
      throw Error('Current request and protected evidence exceed the serving limit; original records retained');
  }
  async tool(call,approved=false){
    this.checkActive();
    await this.phase('executing_tool');
    if(this.state.pending.running===call.id&&call.function.name!=='context_recall'&&!this.isReadOnly(call.function.name))
      throw Object.assign(Error('Previous operation outcome is unknown; verify external state before retrying'),{inDoubt:true});
    if(!this.tools.some(tool=>tool.function.name===call.function.name))
      throw Object.assign(Error('Tool is not available in the current capability scope'),{safeFailure:true});
    let args;
    try {
      args=JSON.parse(call.function.arguments || '{}');
      if(!args||typeof args!=='object'||Array.isArray(args))throw Error('Expected an argument object');
    } catch {throw Object.assign(Error('Tool arguments must be a valid JSON object'),{safeFailure:true});}
    const executionId=this.state.pending.receipts[this.state.pending.index];
    this.state.pending.running=call.id;
    this.recordTimeline({type:'tool.started',id:executionId,name:call.function.name});
    await this.store.save(this.state);
    let value,ref;
    if(call.function.name==='context_recall'){
      if(args.max_chars!==undefined&&(!Number.isSafeInteger(args.max_chars)||args.max_chars<1))throw Error('Invalid memory read limit');
      const requested=Math.min(args.max_chars || 6000,this.readBudget());
      if(['list','search'].includes(args.operation))value=await this.store.find(this.state.originals,args,Math.min(requested,4000));
      else if(['note_list','note_read','note_write'].includes(args.operation))value=await this.store.notes(args,requested);
      else{
        if(!['inspect','read'].includes(args.operation))throw Error('Unsupported memory operation');
        if(!this.state.originals.some(item=>item.ref===args.ref&&item.recallable!==false))throw Error('Source is outside the readable conversation evidence');
        value=await this.store.recall({...args,max_chars:requested},requested);ref=args.ref;
      }
      if(args.operation==='read'){
        let low=0,high=value.text.length;const complete=value;
        while(low<high){const mid=Math.ceil((low+high)/2);const candidate={...complete,text:complete.text.slice(0,mid),next_offset:complete.offset+mid,complete:false};
          if(this.canAdmitResult(candidate))low=mid;else high=mid-1;}
        if(low<complete.text.length){
          if(!low)throw Error('No room for original evidence; reduce the current request');
          value={...complete,text:complete.text.slice(0,low),next_offset:complete.offset+low,complete:false};
        }
      }
      this.event({type:args.operation.startsWith('note_')?'context.note':'context.recovered',operation:args.operation,ref,offset:args.offset || 0});
    }else{
      value=await this.execute({id:call.id,executionId,name:call.function.name,arguments:args,approved,signal:this.signal});
      const record=await this.store.archive(value,{tool:call.function.name});ref=record.ref;
      if(!this.state.originals.some(item=>item.ref===ref))this.state.originals.push(record);
      if(!(this.state.currentTurnSources ||= []).includes(ref))this.state.currentTurnSources.push(ref);
    }
    // Recovery already has the core's canonical result shape. Application
    // adapters transform their own external envelopes only (e.g. KNU value/images).
    const prepared=call.function.name==='context_recall'?{value,images:[]}:await this.prepareResult(value);
    let content=JSON.stringify(prepared.value);
    if(prepared.images?.length){
      const count=prepared.images.reduce((n,m)=>n+m.content.filter(p=>p.type==='image_url').length,0);
      const selected=limit=>{let remaining=limit;return prepared.images.flatMap(m=>{
        const parts=m.content.filter(p=>p.type!=='image_url'||remaining-->0);
        return parts.some(p=>p.type==='image_url')?[{...m,content:parts}]:[];
      });};
      let limit=count;
      while(limit>0&&!this.canAdmitResult(mediaDeliveryCandidate(prepared.value,count,limit,call.function.name,args),selected(limit)))limit--;
      const images=selected(limit);
      prepared.value=mediaDeliveryCandidate(prepared.value,count,limit,call.function.name,args);
      prepared.images=images;content=JSON.stringify(prepared.value);
    }
    if(!this.canAdmitResult(prepared.value) && call.function.name==='context_recall')throw Error('Memory result exceeds available space; narrow the range or filters');
    if(!this.canAdmitResult(prepared.value) && call.function.name!=='context_recall'){
      const original=content;let size=Math.max(0,this.readBudget()-512),candidate;
      for(;;){
        candidate={archived_original:ref,tool:call.function.name,characters:original.length,
          ...resultPreview(original,size),content_scope:'preview',next_action:'context_recall',next_arguments:{operation:'read',ref,offset:0}};
        if(this.canAdmitResult(candidate,prepared.images))break;
        if(!size)throw Error('No room for even the source pointer; original retained');
        size=Math.floor(size/2);
      }
      content=JSON.stringify(candidate);
    }
    this.state.messages.push({role:'tool',name:call.function.name,tool_call_id:call.id,content,_source:ref});
    (this.state.turn.toolActivity ||= []).push({id:executionId,name:call.function.name,status:'completed'});
    (this.state.receipts ||= {})[executionId]=ref;
    for(const image of prepared.images || [])(this.state.pending.media ||= []).push({...image,_source:ref,_memory:true});
    delete this.state.pending.running;this.state.pending.index++;
    this.recordTimeline({type:'tool.completed',id:executionId});
    await this.store.save(this.state);
    this.checkActive();
  }
  async executePending(approved=false){
    const pending=this.state.pending;
    while(pending.index<pending.calls.length){
      await this.fit();
      const call=pending.calls[pending.index];
      const executionId=pending.receipts[pending.index];
      try{await this.tool(call,approved);}
      catch(error){
        this.recordTimeline({type:'tool.failed',id:executionId});
        if(error.name==='AbortError'||this.signal?.aborted)throw error;
        if(error.approvalRequired){delete pending.running;await this.phase('awaiting_approval');throw error;}
        if(error.infrastructureFailure||error.inDoubt||(!error.safeFailure&&call.function.name!=='context_recall'&&!this.isReadOnly(call.function.name)&&pending.running))throw error;
        if(pending.running===call.id)
          (this.state.turn.toolActivity ||= []).push({id:executionId,name:call.function.name,status:'failed'});
        this.state.messages.push({role:'tool',tool_call_id:call.id,content:JSON.stringify({error:error.message})});
        delete pending.running;pending.index++;
        await this.store.save(this.state);
      }
      approved=false;
    }
    const outputs=pending.calls.map(call=>this.state.messages.findLast(message=>message.role==='tool'&&message.tool_call_id===call.id)).filter(Boolean);
    const progress=this.state.toolProgress ||= {history:[]};
    const observed=observeProgress(progress,{id:digest(pending.receipts),selection:toolSelection(pending.calls),
      result:digest(outputs.map(message=>message._source || digest(message.content))),
      readOnly:pending.calls.every(call=>this.isReadOnly(call.function.name))});
    if(observed?.warning&&outputs.length){
      const message=outputs.at(-1);let value;try{value=JSON.parse(message.content);}catch{value=message.content;}
      const notice={kind:observed.period===1?'repeated_unchanged_result':'repeated_unchanged_cycle',count:observed.count,period:observed.period,
        message:'These calls supplied no new data. Reuse the evidence already returned, or try a different query or tool if more evidence is needed.'};
      message.content=JSON.stringify(value&&typeof value==='object'&&!Array.isArray(value)?{...value,_agent_loop_notice:notice}:{value,_agent_loop_notice:notice});
      this.event({type:'loop.warning',count:observed.count,period:observed.period,tools:pending.calls.map(call=>call.function.name)});
    }
    this.state.messages.push(...(pending.media || []));
    delete this.state.pending;await this.phase('prompting');
    if(observed?.halt){
      await this.phase('failed');
      throw Object.assign(Error('Repeated identical tool calls made no progress; state retained'),{
        code:'AGENT_REPEATED_TOOL_CALLS',origin:'agent_policy',repeatedToolCall:true,toolName:pending.calls[0].function.name,period:observed.period});
    }
  }
  async run(question,{history=[],requestId}={}){
    await this.store.lock();
    try {
    await this.initialize();
    this.checkActive();
    const fingerprint=digest(question);
    const previous=this.state.turn;
    if(requestId&&previous?.id===requestId&&previous.questionHash!==fingerprint)throw Object.assign(Error('Request identity was reused for different input'),{status:409});
    const same=previous&&(requestId?previous.id===requestId:previous.stage!=='completed'&&(!question||previous.questionHash===fingerprint));
    if(same&&previous.stage==='completed')return this.cachedResult();
    if(same&&previous.candidate)return await this.finish(previous.candidate);
    if(previous&&previous.stage!=='completed'&&!same)throw Object.assign(Error('An unfinished request must be resumed before starting a new request'),{status:409});
    if(this.state.status==='awaiting_approval')throw Error('An existing tool call requires approval');
    if(this.state.pending)await this.executePending();
    if(this.state.compaction)await this.fit();
    this.state.turnSnapshot=await this.store.snapshot(this.state);
    if(!this.state.messages.length&&!this.state.summary)this.state.messages.push(...history.filter(m=>['user','assistant'].includes(m.role)).map(m=>({role:m.role,content:m.content})));
    if(question&&!same){this.state.currentTurnSources=[];this.state.messages.push({role:'user',content:question});
      this.state.turn={id:requestId || randomUUID(),questionHash:fingerprint,stage:'running'};this.state.toolProgress={history:[]};}
    await this.phase('prompting');return await this.continue();
    }finally{await this.store.unlock();}
  }
  async resume(approved){
    await this.store.lock();
    try {
    await this.initialize();
    if(this.state.status!=='awaiting_approval'||!this.state.pending)throw Error('No pending approval');
    if(approved)await this.executePending(true);
    else {
      for(const call of this.state.pending.calls.slice(this.state.pending.index))this.state.messages.push({role:'tool',tool_call_id:call.id,content:'User denied this operation.'});
      delete this.state.pending;await this.store.save(this.state);
    }
    return await this.continue();
    }finally{await this.store.unlock();}
  }
  async continue(){
    let reasoning='',toolRounds=0;
    try{
      for(let step=0;step<this.maxSteps;step++){
        this.checkActive();
        if(this.state.pending)await this.executePending();
        const recovery=this.state.turn?.outputRecovery;
        const continuing=recovery?.active&&recovery.mode==='continue';
        const definitions=this.getTools?await this.getTools():this.baseTools;
        this.tools=continuing?[]:definitions.filter(t=>t.function?.name!=='context_recall');
        if(!continuing&&(this.stableRecall||this.state.originals.length||this.state.summary))this.tools.push(RECALL_TOOL);
        await this.fit();
        // A chat-only compaction can create the first archive during fit().
        if(!continuing&&(this.state.originals.length||this.state.summary)&&!this.tools.some(t=>t.function.name==='context_recall')){
          this.tools.push(RECALL_TOOL);await this.fit();
        }
        this.event({type:'context.occupancy',window:this.window,inputTokens:this.inputEstimate(),estimated:!this.measuredInput});
        await this.phase('streaming');
        const messages=this.frame();const inputEstimate=estimate({messages,tools:this.tools});let response;
        // outputTokens reserves working room for admission/compaction; it is
        // not a hard generation cap. Native provider settings govern output.
        let summaryStarted=false;
        const replyId=randomUUID();
        const textId=item=>item?replyId+':'+item.id:replyId;
        try{response=await this.provider.complete({messages,tools:this.tools,
          onDelta:(text,item)=>this.event({type:'message.delta',id:textId(item),phase:item?.phase,text}),
          onReasoning:text=>this.event({type:'reasoning.delta',text}),
          onReasoningSummary:text=>{
            this.event({type:'reasoning.summary.delta',text,newBlock:!summaryStarted});
            summaryStarted=true;
          }});}
        catch(error){
          if(error.outputLimit){
            this.recordTokenVerification(error);
            if(error.usage)this.event({type:'usage.reported',usage:error.usage,scope:'generation',incomplete:true,rawEstimate:inputEstimate});
            if(recovery||step+1>=this.maxSteps)throw error;
            const fragment=error.partialToolCall||typeof error.partialText!=='string'?'':error.partialText;
            const mode=fragment.trim()?'continue':'retry';
            this.state.turn.outputRecovery={active:true,mode,...(mode==='continue'?{fragment}:{})};
            const input=error.usage?.input_tokens ?? error.usage?.prompt_tokens;
            if(Number.isFinite(input)&&input>0)
              this.state.usageAnchor={input,estimate:inputEstimate,scale:this.state.tokenScale};
            this.measuredInput=null;
            await this.phase('prompting');
            this.event({type:'generation.output_recovery',mode});
            continue;
          }
          if(recovery?.active)throw error;
          if(!error.capacityError||this.state.capacityRetry)throw error;
          if(this.capacityRecovery){
            const capacity=await this.capacityRecovery(error,{window:this.window,failedTokens:this.inputEstimate()+this.outputTokens});
            if(!capacity?.retryAllowed)throw error;
            if(Number.isInteger(capacity.window)&&capacity.window>=8192)this.window=Math.min(this.window,capacity.window);
          }
          this.state.capacityRetry=true;
          const changed=await this.pruneToolResults() || await this.compact();if(!changed)throw error;
          continue;
        }
        delete this.state.capacityRetry;
        this.recordTokenVerification(response);this.measuredInput=null;
        const input=response.usage?.input_tokens ?? response.usage?.prompt_tokens;
        if(Number.isFinite(input)&&input>0){
          this.state.tokenScale=Math.max(this.initialTokenScale,Math.min(32,input/Math.max(1,inputEstimate)));
          this.event({type:'context.occupancy',window:this.window,inputTokens:input,estimated:false});
          this.event({type:'usage.reported',usage:response.usage,rawEstimate:inputEstimate,countKind:'server_reported_with_estimated_pending_delta'});
        }
        const calls=response.toolCalls || [];
        if(continuing&&calls.length)throw Error('Answer continuation returned a tool call');
        const signature=toolSelection(calls);
        const readOnlyBatch=calls.length&&calls.every(call=>this.isReadOnly(call.function.name));
        // Keep the existing pre-execution protection for mutations. Reads must
        // actually run before deciding their result is unchanged: the third
        // request can observe progress after two equal results.
        if(calls.length&&!readOnlyBatch&&selectionStreak(this.state.toolProgress,signature)>=2)throw Object.assign(Error('Repeated identical tool calls made no progress; state retained'),{
          code:'AGENT_REPEATED_TOOL_CALLS',origin:'agent_policy',repeatedToolCall:true,toolName:calls[0].function.name});
        const output=responseMessages(response.responseItems);
        const knownPhase=output.some(item=>['commentary','partial_answer','final_answer'].includes(item.phase));
        const answerItems=output.filter(item=>item.phase!=='commentary'&&item.phase!=='partial_answer');
        if(knownPhase&&!answerItems.length){
          const partial=output.findLast(item=>item.phase==='partial_answer');
          if(partial)answerItems.push(partial);
        }
        const answer=knownPhase&&!calls.length?answerItems.map(item=>item.text).join('\n\n'):response.text;
        if(!calls.length&&!answer?.trim())throw Object.assign(Error('Model returned an empty answer'),{
          code:'MODEL_EMPTY_RESPONSE',origin:'provider_output',usage:response.usage,finishReason:response.finishReason});
        const text=continuing?joinAnswer(recovery.fragment,answer):answer;
        if(continuing&&text===null)throw Error('Answer continuation repeated the partial answer');
        reasoning+=response.reasoning || '';
        this.state.messages.push({role:'assistant',content:text || '',...(response.finishReason?{_finishReason:response.finishReason}:{}),...(calls.length?{tool_calls:calls}:{}),
          ...(!continuing&&response.reasoning?{reasoning_content:response.reasoning}:{}),
          ...(!continuing&&response.responseItems?.length?{_responseItems:response.responseItems}:{})});
        if(recovery?.active){
          recovery.active=false;delete recovery.fragment;delete this.state.usageAnchor;
        }else if(Number.isFinite(input)&&input>0){
          const output=response.usage.output_tokens ?? response.usage.completion_tokens ?? 0;
          const total=response.usage.total_tokens ?? input+output;
          this.state.usageAnchor={input:Math.max(input,total),estimate:estimate({messages:this.frame(),tools:this.tools}),scale:this.state.tokenScale};
        }
        let interim=output.filter(item=>calls.length||knownPhase&&!answerItems.includes(item));
        if(calls.length&&!interim.length&&text?.trim())interim=[{text}];
        // Store accepted public segments, including across a retry after the worker finished.
        for(const item of interim){
          const used=this.state.turn.timelineTextLength || 0;
          const visible=item.text.trim().slice(0,Math.max(0,100_000-used));
          if(!visible)break;
          this.state.turn.timelineTextLength=used+visible.length;
          this.recordTimeline({type:'message.interim',id:item.id===undefined?replyId:textId(item),phase:item.phase,text:visible});
        }
        if(!calls.length){
          const finalId=answerItems.length===1?textId(answerItems[0]):replyId;
          return await this.finish({reply:text,reasoning,toolRounds,finishReason:response.finishReason,finalId});
        }
        toolRounds++;
        this.state.pending={calls,index:0,receipts:calls.map(()=>randomUUID())};await this.store.save(this.state);await this.executePending();
      }
      throw Error('Agent execution step limit reached; resumable state retained');
    }catch(error){
      if(this.state.turn?.outputRecovery?.active)this.state.turn.outputRecovery.active=false;
      if(!error.approvalRequired)await this.phase(error.name==='AbortError'?'cancelled':'failed');throw error;
    }
  }
  cachedResult(){return {...this.state.turn.result,state:this.state};}
  async finish(candidate){
    this.checkActive();
    this.state.turn ||= {id:randomUUID(),stage:'running'};
    this.state.turn.stage='validating';this.state.turn.candidate=candidate;await this.phase('validating');
    try{
      const reply=await this.finalize(candidate.reply,{sourceRefs:this.state.currentTurnSources || [],requestId:this.state.turn.id});
      this.checkActive();if(typeof reply!=='string'||!reply.trim())throw Error('Host returned no validated answer');
      this.state.turn.result={...candidate,reply};delete this.state.turn.candidate;this.state.turn.stage='completed';
      await this.phase('completed');this.event({type:'turn.complete',text:reply});return this.cachedResult();
    }catch(error){await this.phase(this.signal?.aborted?'cancelled':'failed');throw error;}
  }
}
