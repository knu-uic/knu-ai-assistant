import MarkdownIt from "markdown-it";
import DOMPurify from "dompurify";

const markdown = new MarkdownIt({ html: true, linkify: true, breaks: true });

// Link clicks use the existing Tauri opener. Images come from verified DB
// asset previews, never from a URL written in document/model text.
markdown.renderer.rules.link_open = (tokens, index) => {
  const url = String(tokens[index].attrGet("href") || "");
  const action = /^https?:\/\//i.test(url)
    ? `data-external-url="${markdown.utils.escapeHtml(url)}"`
    : "disabled";
  return `<button type="button" class="text-link" ${action}>`;
};
markdown.renderer.rules.link_close = () => "</button>";
markdown.renderer.rules.image = (tokens, index) => markdown.utils.escapeHtml(tokens[index].content);

// Preserve table semantics and merged cells, with scrolling local to each table.
function responsiveTables(html:string):string {
 const template=document.createElement('template');template.innerHTML=html;
 template.content.querySelectorAll('table').forEach(table=>{
  const wrapper=document.createElement('div');wrapper.className='document-table-scroll';
  wrapper.tabIndex=0;wrapper.setAttribute('role','region');wrapper.setAttribute('aria-label','표 · 가로 스크롤');
  table.replaceWith(wrapper);wrapper.append(table);
 });
 return template.innerHTML;
}

export function documentMarkdown(value: unknown): string {
  return responsiveTables(DOMPurify.sanitize(markdown.render(String(value ?? "")), {
    USE_PROFILES: { html: true },
    FORBID_TAGS: ["img", "iframe", "object", "embed", "form", "input", "svg", "math", "style", "script", "a"],
    FORBID_ATTR: ["style", "src", "srcset"],
  }));
}

export function documentPreview(html:string):string {
  return responsiveTables(DOMPurify.sanitize(html,{FORBID_TAGS:["img","iframe","object","embed","script","style","form","input"],FORBID_ATTR:["src","srcset","style"]}));
}

export function attachmentTextMarkup(asset:{kind:string;filename?:string|null;extracted_text?:string|null;extra?:any;preview_html?:string}):string {
  const inlineImage=asset.extra?.duplicate_of?.inline_image_number;
  if(asset.kind==="attachment_image"&&Number.isSafeInteger(inlineImage)&&inlineImage>0){
    return `<p class="muted">본문 그림 ${inlineImage}과 동일한 이미지입니다.</p>`;
  }
  const status=imageOcrStatusMarkup(asset);
  const preview=asset.extra?.document?.content_format==="blocks"&&asset.preview_html
    ? `<div class="attachment-markdown markdown-content">${documentPreview(asset.preview_html)}</div>` : "";
  return status + (preview || (!status ? '<p>정제된 문서 블록이 없습니다.</p>' : ""));
}

function imageOcrMessage(asset:{kind:string;extra?:any}):string {
  if(asset.kind!=="inline_image"&&asset.kind!=="attachment_image")return "";
  const analysis=asset.extra?.analysis;
  if(analysis?.status==="partial")return "일부 영역의 OCR에 실패했습니다. 인식된 내용과 원본 이미지를 확인할 수 있습니다.";
  if(analysis?.status==="blocked")return "OCR 실행 환경을 확인할 수 없습니다. 원본 이미지는 보존했습니다.";
  if(analysis?.status==="failed")return /MinerU length/.test(String(analysis.error))
    ? "OCR 출력 한도에 도달했습니다. 원본 이미지는 보존했습니다."
    : "이미지 OCR에 실패했습니다. 원본 이미지는 보존했습니다.";
  if(analysis?.skipReason==="ocr_disabled")return "OCR이 꺼져 있어 원본 이미지만 저장했습니다.";
  return "";
}

export function imageOcrStatusMarkup(asset:{kind:string;extra?:any}):string {
  const message=imageOcrMessage(asset);
  return message?`<p class="muted">${message}</p>`:"";
}
