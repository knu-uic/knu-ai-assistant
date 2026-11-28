// Independently implemented bounded progress accounting. Compare fresh result
// identities, not presentation stubs, and retain the ledger across a resume.
import {digest} from './store.mjs';

function canonical(value){
  if(Array.isArray(value))return value.map(canonical);
  if(value&&typeof value==='object')return Object.fromEntries(Object.keys(value).sort().map(key=>[key,canonical(value[key])]));
  return value;
}
export function toolSelection(calls){
  return digest(calls.map(call=>{
    const raw=call.function.arguments;let args;try{args=canonical(JSON.parse(raw || '{}'));}catch{args=raw;}
    return [call.function.name,args];
  }));
}
const same=(a,b)=>a.selection===b.selection&&a.result===b.result;

export function selectionStreak(progress,selection){
  const history=progress?.history || [],last=history.at(-1);let count=0;
  if(last?.selection!==selection)return 0;
  for(let i=history.length-1;i>=0&&same(history[i],last);i--)count++;
  return count;
}

export function observeProgress(progress,entry){
  const history=progress.history ||= [];
  if(history.at(-1)?.id===entry.id)return null;
  history.push(entry);if(history.length>20)history.splice(0,history.length-20);
  if(!entry.readOnly)return null;
  for(let period=1;period<=4;period++){
    if(history.length<period*3)continue;
    const tail=history.slice(-period);if(tail.some(item=>!item.readOnly))continue;
    let count=1;
    while(history.length>=(count+1)*period){
      const start=history.length-(count+1)*period;
      if(!tail.every((item,i)=>history[start+i].readOnly&&same(history[start+i],item)))break;
      count++;
    }
    if(count<3)continue;
    // Rotation-independent identity avoids warning again at each position of
    // the same A/B cycle. Fresh results produce a different cycle identity.
    const rotations=tail.map((_,i)=>JSON.stringify([...tail.slice(i),...tail.slice(0,i)].map(item=>[item.selection,item.result])));
    const key=digest(rotations.sort()[0]),warning=progress.warned!==key;
    progress.warned=key;
    return {period,count,warning,halt:count>=5};
  }
  return null;
}
