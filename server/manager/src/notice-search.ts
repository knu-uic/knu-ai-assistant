import './notice-search.css';

const h=(value:unknown)=>String(value??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]!));
const searchIcon='<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" aria-hidden="true"><circle cx="10.5" cy="10.5" r="6.5"/><path d="m16 16 4 4"/></svg>';
const sortIcon='<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M4 6h12M4 12h9M4 18h6M19 9v11m-3-3 3 3 3-3"/></svg>';
const checkIcon='<svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m4 10 4 4 8-8"/></svg>';

export function mountNoticeSearch(panel:HTMLElement,sortSelect:HTMLSelectElement,search:()=>void,
  options:{label?:string}={}){
  const name=options.label||'공지';
  const heading=panel.querySelector<HTMLElement>('.notice-data-heading')!;
  const title=heading.firstElementChild as HTMLElement;
  const toolbar=panel.querySelector<HTMLElement>('.notice-primary-filters')!;
  const label=panel.querySelector<HTMLLabelElement>('.notice-search-field')!;
  const input=label.querySelector<HTMLInputElement>('input')!;
  const filter=panel.querySelector<HTMLButtonElement>('#toggle-notice-filters')!;
  const advanced=panel.querySelector<HTMLElement>('#notice-advanced-filters')!;
  const lead=document.createElement('div');lead.className='notice-heading-main';
  title.before(lead);lead.append(title);
  const form=document.createElement('form');form.className='notice-heading-search';form.setAttribute('role','search');form.setAttribute('aria-label',`${name} 검색`);
  input.type='search';label.classList.add('notice-header-query');filter.type='button';filter.classList.add('notice-search-filter');
  const divider=document.createElement('span');divider.className='notice-search-divider';divider.setAttribute('aria-hidden','true');
  const submit=document.createElement('button');submit.type='submit';submit.className='notice-search-submit';submit.setAttribute('aria-label',`${name} 검색`);submit.title='검색';submit.innerHTML=searchIcon;
  form.append(label,filter,divider,submit);form.onsubmit=event=>{event.preventDefault();search();};lead.append(form);

  const sort=document.createElement('div');sort.className='notice-header-sort';
  const toggle=document.createElement('button');toggle.type='button';toggle.className='notice-sort-toggle';toggle.innerHTML=sortIcon;
  toggle.setAttribute('aria-label',`${name} 정렬`);toggle.setAttribute('aria-haspopup','menu');toggle.setAttribute('aria-expanded','false');
  const menu=document.createElement('div');menu.id='notice-sort-menu';menu.className='notice-sort-menu';menu.setAttribute('popover','auto');menu.setAttribute('role','menu');menu.setAttribute('aria-label',`${name} 정렬`);
  toggle.setAttribute('popovertarget',menu.id);
  toggle.onclick=()=>{
    const rect=toggle.getBoundingClientRect();
    menu.style.top=`${rect.bottom+6}px`;menu.style.left=`${Math.max(10,Math.min(rect.right-190,window.innerWidth-200))}px`;
  };
  menu.addEventListener('toggle',()=>toggle.setAttribute('aria-expanded',String(menu.matches(':popover-open'))));
  const oldLabel=sortSelect.closest('label');sortSelect.hidden=true;sort.append(sortSelect,toggle,menu);oldLabel?.remove();lead.append(sort);
  const updateSort=()=>{
    toggle.title=`정렬 · ${sortSelect.selectedOptions[0]?.textContent||''}`;
    menu.innerHTML=[...sortSelect.options].map(option=>`<button type="button" role="menuitemradio" aria-checked="${option.value===sortSelect.value}" data-sort-value="${h(option.value)}"><span>${h(option.textContent)}</span>${option.value===sortSelect.value?checkIcon:'<span class="notice-sort-check-space"></span>'}</button>`).join('');
    menu.querySelectorAll<HTMLButtonElement>('[data-sort-value]').forEach(button=>button.onclick=()=>{
      sortSelect.value=button.dataset.sortValue!;menu.hidePopover();updateSort();sortSelect.dispatchEvent(new Event('change',{bubbles:true}));toggle.focus();
    });
  };
  sortSelect.addEventListener('change',updateSort);updateSort();
  heading.classList.add('notice-heading-with-search');toolbar.hidden=true;
  heading.after(advanced);
  return {updateSort};
}
