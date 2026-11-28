/** Fit the complete table, including text and merged cells, to its viewport. */
export function fitDocumentTables(root:HTMLElement):()=>void {
 const widths=new WeakMap<Element,number>();
 const observer=new ResizeObserver(entries=>{
  for(const {target} of entries){
   const wrapper=target as HTMLElement,available=wrapper.clientWidth;
   if(!available||widths.get(wrapper)===available)continue;
   widths.set(wrapper,available);
   const table=wrapper.querySelector<HTMLTableElement>(':scope > table');
   if(!table)continue;
   table.style.zoom='1';table.style.width='100%';
   const natural=Math.max(table.scrollWidth,table.getBoundingClientRect().width);
   const scale=Math.min(1,available/natural);
   table.style.width=`${available/scale}px`;
   table.style.zoom=String(scale);
  }
 });
 root.querySelectorAll<HTMLElement>('.document-table-scroll').forEach(wrapper=>observer.observe(wrapper));
 return ()=>observer.disconnect();
}
