import {createInterface} from 'node:readline';
import {capacityIdentity,CapacityRegistry} from './capacity.mjs';
const input=createInterface({input:process.stdin});
for await(const line of input){
 try{
  const request=JSON.parse(line),registry=new CapacityRegistry(request.root),key=capacityIdentity(request.identity);
  let value;
  if(request.action==='resolve')value=await registry.resolve(key,request.options);
  else if(request.action==='success')value=await registry.success(key,request.tokens);
  else if(request.action==='failure')value=await registry.failure(key,request.options);
  else if(request.action==='calibrate')value=await registry.calibrate(key,request.actual,request.estimated);
  else throw Error('Unsupported capacity operation');
  console.log(JSON.stringify({value:value ?? null}));
 }catch(error){console.log(JSON.stringify({error:error.message}));process.exitCode=1;}
 input.close();break;
}
