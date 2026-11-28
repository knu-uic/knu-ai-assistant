import os
from playwright.sync_api import sync_playwright, expect


def test_clear_finished_notifications_preserves_work_and_survives_refresh():
    notices={f'https://school.example/{i}':{'url':f'https://school.example/{i}','title':f'수집 항목 {i}','source_code':'main','queue_order':i,'status':status} for i,status in enumerate(['complete','skipped','excluded','refining','failed','pending'],1)}
    run={'started_at':'notification-test-run-1','status':'running','sources':{'main':{'code':'main','name':'학교 공지'}},'notices':notices}
    with sync_playwright() as p:
        browser=p.chromium.launch(executable_path=os.environ['KNU_EDITOR_TEST_CHROMIUM'])
        page=browser.new_page(viewport={'width':1280,'height':1000});errors=[];page.on('pageerror',lambda e:errors.append(str(e)))
        base=os.getenv('KNU_EDITOR_TEST_URL','http://127.0.0.1:5188')+'/tests/console-shell.html'
        def open_queue():
            page.locator('nav [data-tab=management]').click()
            if not page.locator('.crawl-queue-popover').is_visible():page.locator('#crawl-queue-toggle').click()
            if page.locator('.queue-all').count():page.locator('.queue-all').click()
        def refresh_queue():
            page.locator('#refresh').click()
            expect(page.locator('#crawl-queue-toggle')).to_be_visible()
            if not page.locator('.crawl-queue-popover').is_visible():page.locator('#crawl-queue-toggle').click()
            if page.locator('.queue-all').count():page.locator('.queue-all').click()
        page.goto(base);page.wait_for_selector('#power');page.evaluate('run=>window.setCrawlRun(run)',run);open_queue()
        expect(page.locator('.crawl-queue-row')).to_have_count(6)
        page.get_by_role('button',name='모두 지우기',exact=True).click()
        expect(page.locator('.crawl-queue-row')).to_have_count(3)
        expect(page.locator('.crawl-queue-row.complete')).to_have_count(0)
        expect(page.locator('.crawl-queue-row.failed')).to_have_count(1)
        expect(page.locator('.crawl-queue-row.active')).to_have_count(1)
        expect(page.get_by_role('button',name='모두 지우기',exact=True)).to_be_disabled()
        assert page.evaluate('window.readCrawlRun().notices')==notices
        assert page.evaluate('window.adminWrites')==[]
        # Persist across the manager's page reload, without changing stored records.
        page.reload();page.wait_for_selector('#power');page.evaluate('run=>window.setCrawlRun(run)',run);open_queue()
        expect(page.locator('.crawl-queue-row')).to_have_count(3)
        expect(page.locator('.header-stat.storage')).to_contain_text('128건')
        # A later completion in this run is a fresh notification, not part of the clear.
        run['notices']['https://school.example/4']['status']='complete'
        page.evaluate('run=>window.setCrawlRun(run)',run);refresh_queue()
        expect(page.locator('.crawl-queue-row.complete')).to_have_count(1)
        expect(page.get_by_role('button',name='모두 지우기',exact=True)).to_be_enabled()
        # The same URL in a new collection is visible again.
        next_run={'started_at':'notification-test-run-2','status':'complete','notices':{key:value for key,value in notices.items() if value['status']=='complete'}}
        page.evaluate('run=>window.setCrawlRun(run)',next_run);refresh_queue()
        expect(page.locator('.crawl-queue-row.complete')).to_have_count(2)
        page.get_by_role('button',name='모두 지우기',exact=True).click()
        expect(page.locator('.crawl-queue-row')).to_have_count(0)
        expect(page.locator('#crawl-queue-toggle')).to_contain_text('알림 없음')
        expect(page.locator('.queue-empty')).to_contain_text('표시할 수집 알림이 없습니다')
        expect(page.get_by_role('button',name='모두 지우기',exact=True)).to_be_disabled()
        assert page.evaluate('window.adminWrites')==[]
        assert not errors
        browser.close()
