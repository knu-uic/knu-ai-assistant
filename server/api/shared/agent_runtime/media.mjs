// First-party image delivery metadata; originals stay in the document service.
import {createHash} from 'node:crypto';
export function mediaDeliveryCandidate(value,count,limit,tool,args={}){
 if(!Number.isInteger(count)||!Number.isInteger(limit)||limit<0||limit>count)throw Error('Invalid media admission count');
 if(!count)return value;
 const out=structuredClone(value&&typeof value==='object'&&!Array.isArray(value)?value:{result:value});
 let marker=0;
 const receipt=v=>{if(!v||typeof v!=='object')return;if(v.type==='image'&&v.delivered===true){v.delivered=marker++<limit;return;}for(const child of Object.values(v))receipt(child);};
 receipt(out);
 out.image_delivery={requested:count,delivered:limit,deferred:count-limit,
  delivered_image_indices:Array.from({length:limit},(_,i)=>i),deferred_image_indices:Array.from({length:count-limit},(_,i)=>i+limit)};
 if(limit===count)return out;
 const ref=out.file_ref || out.image_ref || out.related_images?.find(i=>i.image_ref)?.image_ref;
 out.budget_mode='client_remaining_tokens';
 out.budget_resource=createHash('sha256').update(JSON.stringify(['source_media',ref || [tool,args]])).digest('hex');
 out.status=limit?'partial':'image_exceeds_budget';
 out.tool_execution_completed=true;
 out.message='Only image_delivery.delivered images were provided to the model. Deferred images have not been visually inspected. Read only the remaining images needed for the task; a pending image is not missing source data.';
 const key=['pages','slides'].find(k=>Array.isArray(out[k]));
 const rows=key?out[key]:[];
 const imageRows=rows.filter(p=>p.image_sha256);
 if(key&&imageRows.length===count){
  let seen=0,end=0;
  for(const row of rows){if(row.image_sha256&&seen===limit)break;end++;if(row.image_sha256)seen++;}
  const kept=rows.slice(0,end),pending=rows.slice(end);
  out[key]=kept;
  out.image_delivery.delivered_pages=kept.filter(p=>p.image_sha256).map(p=>p.page);
  out.image_delivery.deferred_pages=pending.filter(p=>p.image_sha256).map(p=>p.page);
  if(pending.length&&pending.every(p=>Number.isInteger(p.page))){
   out.next_action=tool;out.next_arguments={...args,page_start:pending[0].page,page_end:pending.at(-1).page};
  }
 }else if(tool.endsWith('images_read')&&out.image_ref){
  out.next_action=tool;out.next_arguments={image_ref:out.image_ref};
 }else if(tool.endsWith('images_crop_page')&&out.related_images?.some(i=>i.image_ref)){
  out.next_action=tool.slice(0,-'images_crop_page'.length)+'images_read';
  out.next_arguments={image_ref:out.related_images.find(i=>i.image_ref).image_ref};
 }
 // An opaque action may already have written data. Never recommend replaying
 // an arbitrary original action merely to recover its preview image.
 return out;
}
