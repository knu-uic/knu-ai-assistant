import {expandDisclosure} from './disclosure';

type Source={code:string;name:string;group_path:string[]};
type Branch={id:string;label:string;branches:Branch[];sources:Source[]};
const labels:Record<string,string>={notice:'공지',school:'학교 공지',department:'학과 공지',academic:'대학생활',curriculum:'교과과정',guide:'안내'};
const h=(value:string)=>value.replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]!));

export function crawlSourceTree(sources:Source[],selected:Set<string>){
  const roots:Branch[]=[];
  for(const source of sources){
    let branches=roots,parent:Branch|undefined,path='';
    for(const id of source.group_path){
      path+=(path?'/':'')+id;
      parent=branches.find(branch=>branch.id===path);
      if(!parent){parent={id:path,label:labels[id]||id,branches:[],sources:[]};branches.push(parent);}
      branches=parent.branches;
    }
    parent?.sources.push(source);
  }
  const render=(branch:Branch):string=>`<section class="source-tree-branch" data-source-branch="${h(branch.id)}">
    <div class="source-tree-heading"><label><input type="checkbox" data-source-group aria-label="${h(branch.label)} 전체 선택"><strong>${h(branch.label)}</strong><small data-source-count></small></label><button type="button" class="source-tree-toggle" aria-label="${h(branch.label)} 접기" aria-expanded="true"><svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.6" aria-hidden="true"><path d="m6 8 4 4 4-4"/></svg></button></div>
    <div class="disclosure-content"><div class="source-tree-children">${branch.branches.map(render).join('')}${branch.sources.map(source=>`<label class="source-tree-leaf"><input type="checkbox" data-source="${h(source.code)}" ${selected.has(source.code)?'checked':''}><span>${h(source.name)}</span></label>`).join('')}</div></div>
  </section>`;
  return `<div class="source-tree">${roots.map(render).join('')}</div>`;
}

export function bindCrawlSourceTree(root:HTMLElement){
  const branches=[...root.querySelectorAll<HTMLElement>('[data-source-branch]')];
  const sync=()=>{for(const branch of branches){
    const leaves=[...branch.querySelectorAll<HTMLInputElement>('[data-source]')];
    const count=leaves.filter(leaf=>leaf.checked).length;
    const group=branch.querySelector<HTMLInputElement>('[data-source-group]')!;
    group.checked=leaves.length>0&&count===leaves.length;group.indeterminate=count>0&&count<leaves.length;
    branch.querySelector('[data-source-count]')!.textContent=`${count} / ${leaves.length}`;
  }};
  for(const branch of branches){
    const group=branch.querySelector<HTMLInputElement>('[data-source-group]')!;
    group.onchange=()=>{branch.querySelectorAll<HTMLInputElement>('[data-source]').forEach(leaf=>leaf.checked=group.checked);sync();};
    const toggle=branch.querySelector<HTMLButtonElement>('.source-tree-toggle')!;
    toggle.onclick=()=>{const expanded=toggle.getAttribute('aria-expanded')!=='true';const content=branch.querySelector<HTMLElement>(':scope > .disclosure-content')!;toggle.setAttribute('aria-expanded',String(expanded));toggle.setAttribute('aria-label',branch.querySelector('strong')!.textContent+(expanded?' 접기':' 펼치기'));expandDisclosure(content,expanded);};
  }
  root.querySelectorAll<HTMLInputElement>('[data-source]').forEach(leaf=>leaf.onchange=sync);
  sync();
}
