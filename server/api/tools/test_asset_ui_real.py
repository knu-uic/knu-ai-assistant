"""Manager HTML/JS + real PostgreSQL-backed API; only Tauri shell is mocked."""
import argparse
import json
from pathlib import Path
from playwright.sync_api import sync_playwright

def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("--output",type=Path,required=True)
    parser.add_argument("--title",default="DB 사진 미리보기 검증")
    parser.add_argument("--expected-images",type=int,default=2)
    args=parser.parse_args()
    args.output.mkdir(parents=True,exist_ok=True)
    state={"running":True,"api_running":True,"worker_running":False,"database_running":True,"redis_running":False,
        "deployment_mode":"native-development","data_root":"isolated acceptance DB","url":"http://127.0.0.1:18086",
        "admin_token":"","server_root":"acceptance fixture","python_path":"private Python","logs":[],"show_dock_icon":False}
    with sync_playwright() as p:
        browser=p.chromium.launch(headless=True)
        page=browser.new_page(viewport={"width":1280,"height":1100})
        page.add_init_script("window.__TAURI_INTERNALS__={invoke:async(command)=>{if(command==='runtime_status')return "+json.dumps(state)+";throw new Error('Unexpected mutation: '+command)}}")
        errors=[];writes=[]
        page.on("pageerror",lambda error:errors.append(str(error)))
        page.on("request",lambda request:writes.append(request.url) if request.method not in {"GET","OPTIONS"} else None)
        page.goto("http://127.0.0.1:15174/")
        page.get_by_role("button",name="데이터 관리",exact=True).click()
        page.locator("[data-notice]").filter(has_text=args.title).click()
        page.locator("#notice-detail .processing-results > summary").click()
        page.wait_for_function("expected=>document.querySelectorAll('[data-asset-preview]').length===expected && [...document.querySelectorAll('[data-asset-preview]')].every(img=>img.naturalWidth>0)",arg=args.expected_images)
        images=page.locator("[data-asset-preview]")
        page.locator("#notice-detail .processing-results").scroll_into_view_if_needed()
        page.screenshot(path=str(args.output/"manager-db-images.png"),full_page=True)
        assert images.count()==args.expected_images and not errors and not writes,(images.count(),errors,writes)
        widths=images.evaluate_all("images=>images.map(img=>img.naturalWidth)")
        result={"manager_images":images.count(),"widths":widths,"page_errors":errors,"writes":writes,"scope":"Actual manager UI + PostgreSQL API; Tauri runtime_status only mocked"}
        (args.output/"ui.json").write_text(json.dumps(result,ensure_ascii=False,indent=2),encoding="utf-8")
        print(json.dumps(result,ensure_ascii=False))
        browser.close()

if __name__=="__main__":main()
