import os
from playwright.sync_api import sync_playwright, expect


def test_network_console_saves_copies_refreshes_and_handles_errors():
    with sync_playwright() as p:
        browser = p.chromium.launch(executable_path=os.environ['KNU_EDITOR_TEST_CHROMIUM'])
        page = browser.new_page(viewport={'width':1280,'height':1000})
        errors = []
        page.on('pageerror', lambda error: errors.append(str(error)))
        page.goto(os.getenv('KNU_EDITOR_TEST_URL','http://127.0.0.1:5188')+'/tests/network-settings.html')
        page.wait_for_function('window.ready')
        expect(page.locator('#network-overview')).to_contain_text('연결 서비스 실행 중')
        expect(page.locator('[name=host], [name=publicBaseUrl], [name=tlsCertPath]')).to_have_count(0)
        expect(page.locator('#network-addresses')).not_to_contain_text('127.0.0.1')
        expect(page.locator('#network-security details')).not_to_have_attribute('open','')
        page.evaluate("Object.defineProperty(navigator,'clipboard',{value:{writeText:async value=>{window.copied=value}}})")
        page.get_by_role('button',name='앱 서버 주소 복사',exact=True).click()
        assert page.evaluate('window.copied') == 'https://100.88.1.2:8443'
        page.locator('[name=port]').fill('8123')
        page.get_by_role('button',name='변경 사항 적용').click()
        assert page.evaluate('window.saved[0]') == {'port':8123}
        assert page.evaluate('window.changed')
        expect(page.locator('#network-local-url')).to_have_text('http://127.0.0.1:8123')
        expect(page.locator('#network-addresses')).to_contain_text('https://100.88.1.2:8443/api/mcp/')
        page.get_by_text('루트 인증서 위치',exact=True).click()
        page.get_by_role('button',name='인증서 경로 복사',exact=True).click()
        assert page.evaluate('window.copied') == '/test/caddy/pki/authorities/local/root.crt'
        page.evaluate('window.fail=true')
        page.get_by_role('button',name='변경 사항 적용').click()
        expect(page.locator('#network-error')).to_contain_text('포트 사용 중')
        expect(page.get_by_role('button',name='변경 사항 적용')).to_be_enabled()
        # A status refresh must not discard unsaved input or imply a healthy API.
        page.locator('[name=port]').fill('8124')
        page.evaluate('window.setNetworkState({gatewayRunning:false})')
        page.get_by_role('button',name='상태 새로고침').click()
        expect(page.locator('#network-overview')).to_contain_text('일부 서비스 중지')
        expect(page.locator('[name=port]')).to_have_value('8124')
        expect(page.locator('#network-security details')).to_have_attribute('open','')
        page.evaluate('window.setNetworkState({apiRunning:false,gatewayRunning:false,clientUrls:[],mcpUrls:[],certificatePath:null})')
        page.get_by_role('button',name='상태 새로고침').click()
        expect(page.locator('#network-overview')).to_contain_text('연결 서비스 중지')
        expect(page.locator('#network-addresses')).to_contain_text('등록된 접속 주소가 없습니다')
        page.set_viewport_size({'width':390,'height':850})
        assert page.evaluate('document.documentElement.scrollWidth<=innerWidth')
        assert not errors
        browser.close()
