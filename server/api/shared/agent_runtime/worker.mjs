// Credential-free executable on disk; selected provider credentials arrive only
// over the private stdin pipe and are never written into conversation state.
import {createInterface} from 'node:readline';
import {randomUUID} from 'node:crypto';
import path from 'node:path';
import {AgentRuntime} from './engine.mjs';
import {ModelProvider} from './provider.mjs';
import {CapacityRegistry,capacityIdentity,classifyCapacityError} from './capacity.mjs';
import {SourceReview,sourceReviewKey} from './source-review.mjs';

const waiting=new Map();let started=false,activeEngine,fitQueue=Promise.resolve();
const cancellation=new AbortController();
const send=value=>process.stdout.write(JSON.stringify(value)+'\n');
const input=createInterface({input:process.stdin});
input.on('line',async line=>{
  try{
    const frame=JSON.parse(line);
    if(frame.type==='fit_request'){
      if(!activeEngine)throw Error('No active engine');
      fitQueue=fitQueue.then(async()=>{
        let fits=activeEngine.canAdmitResult(frame.value);
        if(!fits&&activeEngine.selection().length){
          await activeEngine.pruneToolResults();fits=activeEngine.canAdmitResult(frame.value);
          if(!fits){await activeEngine.compact();fits=activeEngine.canAdmitResult(frame.value);}
        }
        send({type:'fit_result',id:frame.id,fits});
      }).catch(error=>{
        error.infrastructureFailure=true;
        send({type:'fit_result',id:frame.id,error:error.message});
        for(const pending of waiting.values())pending.reject(error);
        waiting.clear();
      });
      return;
    }
    if(['tool_result','catalog_result','finalize_result'].includes(frame.type)){
      const pending=waiting.get(frame.id);if(!pending)throw Error('Unknown host callback');
      waiting.delete(frame.id);frame.error?pending.reject(Object.assign(Error(frame.error.message),frame.error)):pending.resolve(frame.result);return;
    }
    if(started||frame.type!=='run')throw Error('Invalid worker request');started=true;
    const readOnly=new Set(frame.readOnlyTools || []);
    const capacity=frame.operational?new CapacityRegistry(frame.operational.root):null;
    const capacityKey=capacity?capacityIdentity(frame.operational.identity):null;
    if(frame.sourceReview){
      const reviewKey=sourceReviewKey(frame.question,frame.sourceReview,frame.requestId);
      const review=new SourceReview({root:path.join(frame.root,reviewKey),signal:cancellation.signal,batchTokens:frame.sourceReview.batchTokens,
        event:event=>send({type:'event',event:{...event,reviewId:reviewKey}}),
        createEngine:async role=>{
          const engine=new AgentRuntime({...role,provider:new ModelProvider({...frame.provider,signal:cancellation.signal}),
            window:frame.provider.contextWindow,initialTokenScale:frame.estimateScale ?? 1.25,signal:cancellation.signal,
            profile:capacityKey || JSON.stringify([frame.provider.baseUrl,frame.provider.model,frame.provider.mode]),
            isReadOnly:name=>name==='context_recall'||role.tools.some(t=>t.function.name===name),
            capacityRecovery:capacity?async(error,attempt)=>{
              const reason=classifyCapacityError(error);if(!reason)return null;
              const result=await capacity.failure(capacityKey,{...attempt,reason,countKind:'estimated'});
              return {retryAllowed:result.ceiling>=64000,window:result.ceiling};
            }:null});
          activeEngine=engine;return engine;
        }});
      const result=await review.run(frame.question,frame.sourceReview.sources);
      send({type:'result',reply:result.reply,context:{engine:'codmes-agent',strategy:'source-review',quality:result.quality,
        coverage:result.coverage,verificationIssues:result.verificationIssues}});input.close();return;
    }
    const engine=new AgentRuntime({root:frame.root,instructions:frame.instructions,tools:frame.tools,
      getTools:()=>new Promise((resolve,reject)=>{
        const id=randomUUID();waiting.set(id,{resolve,reject});send({type:'catalog',id});
      }),
      window:frame.provider.contextWindow,profile:capacityKey || JSON.stringify([frame.provider.baseUrl,frame.provider.model,frame.provider.mode]),
      initialTokenScale:frame.estimateScale ?? 1.25,signal:cancellation.signal,
      provider:new ModelProvider({...frame.provider,signal:cancellation.signal}),
      ...(frame.finalize?{finalize:(text,metadata)=>new Promise((resolve,reject)=>{
        const id=randomUUID();waiting.set(id,{resolve,reject});send({type:'finalize',id,text,...metadata});
      })}:{}),
      capacityRecovery:capacity?async(error,attempt)=>{
        const reason=classifyCapacityError(error);if(!reason)return null;
        const result=await capacity.failure(capacityKey,{...attempt,reason,countKind:'estimated'});
        return {retryAllowed:result.ceiling>=64000,window:result.ceiling};
      }:null,
      event:event=>send({type:'event',event}),isReadOnly:name=>name==='context_recall'||readOnly.has(name),
      execute:call=>new Promise((resolve,reject)=>{
        const id=randomUUID();waiting.set(id,{resolve,reject});send({type:'tool',id,call,budgetChars:engine.readBudget()});
      }),prepareResult:result=>({value:result.value,images:result.images || []})});
    activeEngine=engine;
    const result=frame.resume?await engine.resume(frame.approved===true):await engine.run(frame.question,{history:frame.history || [],requestId:frame.requestId});
    send({type:'result',reply:result.reply,toolActivity:result.state.turn.toolActivity || [],timeline:result.state.turn.timeline || [],finalId:result.finalId,context:{engine:'codmes-agent',compactions:result.state.compactions || 0,prunings:result.state.prunings || 0,
      revision:result.state.revision,id:result.state.id,tokenCount:result.state.lastTokenCount}});input.close();
  }catch(error){send({type:'error',error:{message:error.message,status:error.status,approvalRequired:error.approvalRequired,
    code:error.code,origin:error.origin,finishReason:error.finishReason,capacityError:error.capacityError,outputLimit:error.outputLimit}});input.close();}
});
input.on('close',()=>{
  if(activeEngine?.state?.status!=='completed'){
    const error=new DOMException('Host disconnected','AbortError');cancellation.abort(error);
    for(const pending of waiting.values())pending.reject(error);waiting.clear();
  }
});
