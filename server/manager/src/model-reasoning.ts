type ReasoningChoice = string | boolean;
type ModelTarget = {provider:string; model:string; base_url:string};
type ModelConnection = ModelTarget & {api_key:string|null};
type ReasoningOptions = {
  status:"available"|"unsupported"|"unavailable";
  options:ReasoningChoice[];
  default:ReasoningChoice|null;
  initial?:ReasoningChoice;
  on_alias?:string;
};

const labels:Record<string,string>={
  off:"끄기", false:"끄기", none:"끄기", on:"켜기", true:"켜기",
  minimal:"최소", low:"낮음", medium:"보통", high:"높음", xhigh:"매우 높음", max:"최대",
};
const label=(value:ReasoningChoice)=>Object.hasOwn(labels,String(value))?labels[String(value)]:String(value);
const targetKey=({provider,model,base_url}:ModelTarget)=>JSON.stringify([provider,model,base_url.trim().replace(/\/+$/,"")]);

export function modelReasoningMarkup(id:string, title:string){
  return `<label>${title}<select id="${id}" aria-describedby="${id}-status" disabled><option value="">추론 옵션 확인 중…</option></select><small id="${id}-status" role="status"></small></label>`;
}

export function bindModelReasoning(id:string, config:{
  connection:()=>ModelConnection;
  saved:()=>ModelTarget & {reasoning_effort?:ReasoningChoice|null};
  save:HTMLButtonElement;
  load:(connection:ModelConnection,signal:AbortSignal)=>Promise<ReasoningOptions>;
}){
  const select=document.querySelector<HTMLSelectElement>(`#${id}`)!;
  const status=document.querySelector<HTMLElement>(`#${id}-status`)!;
  let target="", choice:ReasoningChoice|null=null, request:AbortController|undefined;

  function sync(connection:ModelConnection){
    const current=targetKey(connection);
    if(current===target)return;
    target=current;
    const saved=config.saved();
    choice=current===targetKey(saved)?saved.reasoning_effort??null:null;
  }

  function disable(text:string, detail=""){
    select.disabled=true;
    select.replaceChildren(new Option(text,""));
    status.textContent=detail;
    select.dispatchEvent(new Event("input",{bubbles:true}));
  }

  function loading(){
    request?.abort();
    sync(config.connection());
    config.save.disabled=true;
    disable("추론 옵션 확인 중…");
  }

  function unavailable(text="추론 옵션을 확인할 수 없음"){
    request?.abort();
    sync(config.connection());
    disable(text);
    config.save.disabled=false;
  }

  async function refresh(){
    const connection=config.connection();
    if(!connection.model){unavailable("모델을 선택하세요");return;}
    loading();
    const current=new AbortController();
    request=current;
    try{
      const result=await config.load(connection,current.signal);
      if(current.signal.aborted||!select.isConnected)return;
      const modelDefault=result.default===null?"":`모델 기본값 · ${label(result.default)}`;
      if(result.status==="unsupported"){
        choice=null;
        disable("추론 옵션 없음",modelDefault);
        return;
      }
      if(result.status!=="available"||!result.options.length){
        disable("추론 옵션을 확인할 수 없음","서버가 이 모델의 추론 옵션을 제공하지 않습니다.");
        return;
      }
      if(choice==="on"&&result.on_alias!==undefined)choice=result.on_alias;
      if(choice===null||!result.options.includes(choice))choice=result.initial??result.options[0];
      select.replaceChildren(...result.options.map(value=>new Option(label(value),JSON.stringify(value))));
      select.value=JSON.stringify(choice);
      select.disabled=result.options.length===1;
      status.textContent=modelDefault;
      select.dispatchEvent(new Event("input",{bubbles:true}));
    }catch{
      if(!current.signal.aborted&&select.isConnected)
        disable("추론 옵션 조회 실패","모델 목록을 새로고침하면 다시 확인합니다.");
    }finally{
      if(!current.signal.aborted)config.save.disabled=false;
    }
  }

  select.onchange=()=>{choice=select.value?JSON.parse(select.value):null;};
  return {get choice(){return choice;}, get selectedLabel(){return select.selectedOptions[0]?.textContent||"";},
    loading, unavailable, refresh};
}
