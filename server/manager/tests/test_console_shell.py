import os
from playwright.sync_api import sync_playwright, expect


def test_primary_menus_have_one_top_header_and_icon_refresh():
    with sync_playwright() as p:
        browser=p.chromium.launch(executable_path=os.environ['KNU_EDITOR_TEST_CHROMIUM'])
        page=browser.new_page(viewport={'width':1440,'height':1050})
        errors=[];page.on('pageerror',lambda error:errors.append(str(error)))
        page.goto(os.getenv('KNU_EDITOR_TEST_URL','http://127.0.0.1:5188')+'/tests/console-shell.html')
        expect(page.locator('#view')).to_contain_text('서버 대시보드')
        for menu,heading in [('network','네트워크 서비스'),('dashboard','서버 대시보드'),('tools','도구 카탈로그'),('logs','최근 로그'),('management','공지 목록')]:
            page.locator(f'nav [data-tab="{menu}"]').click()
            expect(page.locator('#view')).to_contain_text(heading)
            expect(page.locator('#view .error')).to_have_count(0)
            visible=page.get_by_role('button',name='새로고침',exact=True) if menu!='network' else page.get_by_role('button',name='상태 새로고침',exact=True)
            expect(visible).to_have_count(1)
            expect(visible).to_be_visible()
            assert visible.inner_text()==''
            assert visible.bounding_box()['width']<=32
            if menu in ['network','dashboard','tools']:
                expect(page.locator('#page-header')).to_be_hidden()
                assert page.locator('#view').bounding_box()['y']<=32
            visible.click()
            expect(page.locator('#view')).to_contain_text(heading)
            assert page.evaluate('document.documentElement.scrollWidth<=innerWidth')
        page.get_by_role('button',name='계정',exact=True).click()
        expect(page.locator('#view')).to_contain_text('학생 계정 0개')
        assert not errors
        browser.close()


def test_server_start_gives_immediate_feedback_and_recovers_after_failure():
    with sync_playwright() as p:
        browser=p.chromium.launch(executable_path=os.environ['KNU_EDITOR_TEST_CHROMIUM'])
        page=browser.new_page(viewport={'width':1280,'height':1000})
        errors=[];page.on('pageerror',lambda error:errors.append(str(error)))
        page.goto(os.getenv('KNU_EDITOR_TEST_URL','http://127.0.0.1:5188')+'/tests/console-shell.html')
        page.wait_for_selector('#power')
        page.evaluate("window.setRuntimeState({running:false,api_running:false,worker_running:false,database_running:false,redis_running:false});window.delayPower=true")
        page.locator('#dashboard-refresh').click()
        expect(page.locator('#power')).to_have_text('서버 실행')
        page.locator('#power').click()
        expect(page.locator('#power')).to_contain_text('시작 중')
        expect(page.locator('#power')).to_be_disabled()
        expect(page.locator('#power')).to_have_attribute('aria-busy','true')
        expect(page.locator('#server-operation')).to_be_visible()
        page.evaluate("document.querySelector('#power').click()")
        assert page.evaluate('window.powerCalls')==1
        # The UI remains interactive while native completion is pending.
        page.get_by_text('실행 환경 경로',exact=True).click()
        expect(page.locator('.console-environment')).to_have_attribute('open','')
        page.evaluate("window.setRuntimeState({operation_message:'KNU API 응답을 기다리고 있습니다.'})")
        expect(page.locator('#server-operation')).to_contain_text('KNU API 응답을 기다리고 있습니다.')
        page.evaluate('window.finishPower(true)')
        expect(page.locator('#power')).to_have_text('서버 종료')
        expect(page.locator('#power')).to_be_enabled()
        expect(page.locator('#server-operation')).to_be_hidden()
        expect(page.locator('.console-environment')).to_have_attribute('open','')
        page.locator('#power').click()
        expect(page.locator('#power')).to_contain_text('종료 중')
        page.evaluate('window.finishPower(false)')
        expect(page.locator('#power')).to_be_enabled()
        expect(page.locator('#server-operation')).to_contain_text('테스트 서버 시작 실패')
        page.locator('#power').click()
        page.locator('nav [data-tab=network]').click()
        expect(page.locator('#view')).to_contain_text('네트워크 서비스')
        page.evaluate('window.finishPower(true)')
        expect(page.locator('#aside-state')).to_have_text('서버 중지됨')
        expect(page.locator('nav [data-tab=network]')).to_have_class('active')
        expect(page.locator('#view')).to_contain_text('네트워크 서비스')
        assert not errors
        browser.close()
