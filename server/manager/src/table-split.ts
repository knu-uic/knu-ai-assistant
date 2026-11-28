import type { Editor } from '@tiptap/core';
import type { Node as DocumentNode } from '@tiptap/pm/model';
import { TextSelection } from '@tiptap/pm/state';
import { CellSelection, TableMap } from '@tiptap/pm/tables';

function selectedCell(editor:Editor){
 const {selection,doc}=editor.state;
 let cellPos:number|undefined;
 if(selection instanceof CellSelection){
  if(selection.$anchorCell.pos!==selection.$headCell.pos)return null;
  cellPos=selection.$anchorCell.pos;
 }else{
  for(let depth=selection.$from.depth;depth>0;depth--){
   if(['cell','header_cell'].includes(selection.$from.node(depth).type.spec.tableRole||'')){cellPos=selection.$from.before(depth);break;}
  }
  if(!selection.empty){
   let endCell:number|undefined;
   for(let depth=selection.$to.depth;depth>0;depth--){
    if(['cell','header_cell'].includes(selection.$to.node(depth).type.spec.tableRole||'')){endCell=selection.$to.before(depth);break;}
   }
   if(endCell!==cellPos)return null;
  }
 }
 if(cellPos===undefined)return null;
 const position=doc.resolve(cellPos);
 for(let depth=position.depth;depth>0;depth--){
  if(position.node(depth).type.spec.tableRole==='table'){
   const table=position.node(depth),tablePos=position.before(depth),map=TableMap.get(table);
   return {table,tablePos,map,rect:map.findCell(cellPos-tablePos-1)};
  }
 }
 return null;
}
const gcd=(a:number,b:number):number=>b?gcd(b,a%b):a;

/** Refine only grid lines crossing the selected cell, preserving its neighbours. */
export function splitSelectedCell(editor:Editor,rows:number,columns:number):boolean {
 if(!Number.isInteger(rows)||!Number.isInteger(columns)||rows<1||columns<1||rows>10||columns>10||rows*columns===1)return false;
 const selected=selectedCell(editor);if(!selected)return false;
 const {table,tablePos,map,rect}=selected;
 const height=rect.bottom-rect.top,width=rect.right-rect.left;
 const rowFactor=rows/gcd(height,rows),columnFactor=columns/gcd(width,columns);
 const rowBoundary=(n:number)=>n+Math.max(0,Math.min(n,rect.bottom)-rect.top)*(rowFactor-1);
 const columnBoundary=(n:number)=>n+Math.max(0,Math.min(n,rect.right)-rect.left)*(columnFactor-1);
 const newHeight=rowBoundary(map.height),newWidth=columnBoundary(map.width);
 if(newHeight>1000||newWidth>1000||newHeight*newWidth>100000)return false;
 const result:{column:number;node:DocumentNode}[][]=Array.from({length:newHeight},()=>[]);
 const rowAttrs=Array.from({length:newHeight},()=>({}));
 table.forEach((row,rowOffset,rowIndex)=>{
  for(let r=rowBoundary(rowIndex);r<rowBoundary(rowIndex+1);r++)rowAttrs[r]=row.attrs;
  row.forEach((cell,cellOffset)=>{
   const old=map.findCell(rowOffset+1+cellOffset);
   const top=rowBoundary(old.top),bottom=rowBoundary(old.bottom),left=columnBoundary(old.left),right=columnBoundary(old.right);
   const colwidth=cell.attrs.colwidth?Array.from({length:old.right-old.left},(_,i)=>{
    const index=old.left+i,factor=index>=rect.left&&index<rect.right?columnFactor:1;
    return Array.from({length:factor},()=>Math.max(1,Math.round(cell.attrs.colwidth[i]/factor)));
   }).flat():null;
   if(old.top===rect.top&&old.left===rect.left){
    const cellHeight=(bottom-top)/rows,cellWidth=(right-left)/columns;
    for(let r=0;r<rows;r++)for(let c=0;c<columns;c++){
     result[top+r*cellHeight].push({column:left+c*cellWidth,node:cell.type.create({...cell.attrs,rowspan:cellHeight,colspan:cellWidth,colwidth:colwidth?.slice(c*cellWidth,(c+1)*cellWidth)||null},r===0&&c===0?cell.content:editor.schema.nodes.paragraph.create())});
    }
   }else result[top].push({column:left,node:cell.type.create({...cell.attrs,rowspan:bottom-top,colspan:right-left,colwidth},cell.content)});
  });
 });
 const replacement=table.type.create(table.attrs,result.map((cells,index)=>editor.schema.nodes.tableRow.create(rowAttrs[index],cells.sort((a,b)=>a.column-b.column).map(cell=>cell.node))));
 const newMap=TableMap.get(replacement);if(newMap.problems?.length)return false;
 const tr=editor.state.tr.replaceWith(tablePos,tablePos+table.nodeSize,replacement);
 const first=tablePos+1+newMap.map[rowBoundary(rect.top)*newMap.width+columnBoundary(rect.left)];
 tr.setSelection(TextSelection.near(tr.doc.resolve(first+1)));
 editor.view.dispatch(tr.scrollIntoView());editor.view.focus();return true;
}

export function openCellSplit(editor:Editor,owner:HTMLElement,status:HTMLElement):boolean {
 const selected=selectedCell(editor);
 if(!selected){status.textContent='나눌 셀 하나를 클릭하거나 선택하세요.';return true;}
 const {rect}=selected;
 const popup=document.createElement('dialog');popup.className='editor-cell-split';
 popup.innerHTML=`<form><h3>셀 나누기</h3><p>기존 내용은 왼쪽 위 셀에 유지됩니다.</p><div class="cell-split-fields"><label>행 수<input name="rows" type="number" min="1" max="10" value="${rect.bottom-rect.top}" required></label><label>열 수<input name="columns" type="number" min="1" max="10" value="${rect.right-rect.left===1&&rect.bottom-rect.top===1?2:rect.right-rect.left}" required></label></div><span data-split-error role="status"></span><div class="cell-split-actions"><button type="button" data-split-cancel>취소</button><button type="submit">나누기</button></div></form>`;
 owner.append(popup);
 popup.querySelector<HTMLButtonElement>('[data-split-cancel]')!.onclick=()=>popup.close();
 popup.querySelector('form')!.onsubmit=event=>{
  event.preventDefault();const form=popup.querySelector('form')!;
  const rows=Number((form.elements.namedItem('rows') as HTMLInputElement).value),columns=Number((form.elements.namedItem('columns') as HTMLInputElement).value);
  if(splitSelectedCell(editor,rows,columns))popup.close();
  else popup.querySelector('[data-split-error]')!.textContent='행·열 수를 확인하세요. 최소 두 셀로 나눠야 합니다.';
 };
 popup.oncancel=event=>{event.stopPropagation();};
 popup.onclose=()=>{popup.remove();editor.view.focus();};popup.showModal();return true;
}
