import http from 'node:http';
import https from 'node:https';
import {Readable} from 'node:stream';
import {createGunzip,createInflate,createBrotliDecompress} from 'node:zlib';

// Model prefill can legitimately take longer than fetch/Undici's independent
// default headers timeout. Use the request's explicit AbortSignal deadline for
// both first-byte waiting and streaming, without a hidden shorter deadline.
export function modelFetch(address,options={},redirects=0){
  const url=new URL(address);
  if(!['http:','https:'].includes(url.protocol))throw Error('Unsupported model URL protocol');
  return new Promise((resolve,reject)=>{
    const headers=Object.fromEntries(new Headers(options.headers));
    if(options.body!==undefined&&!headers['content-length']&&!headers['transfer-encoding'])headers['content-length']=Buffer.byteLength(options.body);
    const request=(url.protocol==='https:'?https:http).request(url,{
      method:options.method || 'GET',headers,signal:options.signal
    },response=>{
      response.on('error',reject);
      const status=response.statusCode;
      if([307,308].includes(status)&&response.headers.location){
        const next=new URL(response.headers.location,url);
        if(next.origin!==url.origin||redirects>=5){
          response.resume();reject(Error('Model endpoint redirect is outside the configured origin or exceeds the limit'));return;
        }
        response.resume();resolve(modelFetch(next,options,redirects+1));return;
      }
      const headers=new Headers();
      for(const [name,value]of Object.entries(response.headers)){
        if(Array.isArray(value))for(const entry of value)headers.append(name,entry);
        else if(value!==undefined)headers.set(name,value);
      }
      const encoding=String(headers.get('content-encoding') || '').toLowerCase();
      const decompress=({gzip:createGunzip,deflate:createInflate,br:createBrotliDecompress})[encoding];
      const stream=decompress?response.pipe(decompress()):response;
      if(decompress)response.on('error',error=>stream.destroy(error));
      if(decompress){headers.delete('content-encoding');headers.delete('content-length');}
      if([204,205,304].includes(status)){
        stream.resume();resolve(new Response(null,{status,headers}));
      }else resolve(new Response(Readable.toWeb(stream),{status,headers}));
    });
    request.setTimeout(0);
    const connecting=setTimeout(()=>request.destroy(Object.assign(Error('Model endpoint connection timed out'),{code:'ETIMEDOUT'})),15000);
    connecting.unref();
    const connected=()=>clearTimeout(connecting);
    request.on('socket',socket=>{if(!socket.connecting)connected();else socket.once(url.protocol==='https:'?'secureConnect':'connect',connected);});
    request.once('response',connected);request.once('error',connected);
    request.on('error',reject);
    request.end(options.body);
  });
}
