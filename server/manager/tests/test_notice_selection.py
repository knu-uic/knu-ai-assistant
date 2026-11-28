import os
from playwright.sync_api import sync_playwright, expect


def notices(count):
    return [{'id':i,'kind':'stored','title':f'테스트 공지 {i:02d}','source':'학교 공지','posted_at':'2026-11-07','category':'학사','storage_bytes':12000} for i in range(1,count+1)]


def open_notices(page,items):
    page.goto(os.getenv('KNU_EDITOR_TEST_URL','http://127.0.0.1:5188')+'/tests/console-shell.html')
    page.wait_for_selector('#power')
    page.evaluate('items=>window.setNoticeFeed(items)',items)
    page.locator('nav [data-tab=management]').click()
    expect(page.locator('[data-notice-select]').first).to_be_hidden()
    expect(page.get_by_role('button',name='선택 삭제',exact=True)).to_be_hidden()
    page.locator('.notice-feed-item').first.click(button='right')
    page.get_by_role('menuitem',name='선택 모드',exact=True).click()
    expect(page.locator('[data-notice-select]').first).to_be_visible()


def test_compact_filters_and_selection_across_pages_with_confirm_cancel():
    with sync_playwright() as p:
        browser=p.chromium.launch(executable_path=os.environ['KNU_EDITOR_TEST_CHROMIUM'])
        page=browser.new_page(viewport={'width':1280,'height':900});errors=[];page.on('pageerror',lambda e:errors.append(str(e)))
        open_notices(page,notices(15))
        expect(page.locator('.list-sync-scope,.list-sync-full')).to_have_count(0)
        for width in [1280,980]:
            page.set_viewport_size({'width':width,'height':900})
            assert page.locator('.notice-primary-filters').bounding_box()['height']<=36
            assert page.locator('#notice-list').bounding_box()['height']>=250
            assert page.evaluate('document.documentElement.scrollWidth<=innerWidth')
        master=page.get_by_role('checkbox',name='이 페이지의 공지 전체 선택')
        master.check();expect(page.locator('[data-notice-select]:checked')).to_have_count(10)
        page.locator('[data-notice-select="1"]').uncheck()
        assert master.evaluate('element=>element.indeterminate')
        page.get_by_role('button',name='선택 해제',exact=True).click()
        page.locator('[data-notice-select="1"]').check()
        page.locator('.notice-pagination').get_by_role('button',name='2',exact=True).click()
        page.locator('[data-notice-select="12"]').check()
        expect(page.locator('.notice-selected-count')).to_have_text('2개 선택')
        # Changing filters resets hidden selections before destructive actions.
        page.locator('#notice-search').fill('테스트 공지 12')
        expect(page.locator('[data-notice-select]')).to_have_count(1)
        expect(page.get_by_role('button',name='선택 삭제',exact=True)).to_be_disabled()
        page.locator('[data-notice-select="12"]').check()
        page.get_by_role('button',name='선택 삭제',exact=True).click()
        expect(page.locator('dialog[open]')).to_contain_text('테스트 공지 12')
        assert page.evaluate('window.deletedNoticeIds')==[]
        page.locator('[data-confirm-cancel]').click()
        expect(page.locator('[data-notice-select="12"]')).to_be_checked()
        page.get_by_role('button',name='선택 삭제',exact=True).click();page.locator('[data-confirm-accept]').click()
        expect(page.locator('[data-notice-select]')).to_have_count(0)
        assert page.evaluate('window.deletedNoticeIds')==[12]
        assert not errors
        browser.close()


def test_partial_delete_keeps_only_failed_items_selected_for_retry():
    with sync_playwright() as p:
        browser=p.chromium.launch(executable_path=os.environ['KNU_EDITOR_TEST_CHROMIUM'])
        page=browser.new_page(viewport={'width':1280,'height':900})
        open_notices(page,notices(3));page.evaluate('window.failDeleteIds=[2]')
        page.get_by_role('checkbox',name='이 페이지의 공지 전체 선택').check()
        page.get_by_role('button',name='선택 삭제',exact=True).click();page.locator('[data-confirm-accept]').click()
        expect(page.locator('.notice-selected-count')).to_have_text('1개 선택')
        expect(page.locator('[data-notice-select="2"]')).to_be_checked()
        expect(page.locator('.toast.bad')).to_contain_text('1건 실패')
        assert page.evaluate('window.deletedNoticeIds')==[1,3]
        page.evaluate('window.failDeleteIds=[]')
        page.get_by_role('button',name='선택 삭제',exact=True).click();page.locator('[data-confirm-accept]').click()
        expect(page.locator('[data-notice-select]')).to_have_count(0)
        assert page.evaluate('window.deletedNoticeIds')==[1,3,2]
        browser.close()


def test_selection_mode_exit_and_context_menu_dismissal():
    with sync_playwright() as p:
        browser=p.chromium.launch(executable_path=os.environ['KNU_EDITOR_TEST_CHROMIUM'])
        page=browser.new_page(viewport={'width':1280,'height':900})
        open_notices(page,notices(3))
        page.locator('[data-notice-select="1"]').check()
        page.get_by_role('button',name='선택 완료',exact=True).click()
        expect(page.locator('[data-notice-select]').first).to_be_hidden()
        expect(page.locator('[data-notice-select]:checked')).to_have_count(0)
        page.locator('.notice-feed-item').first.click(button='right')
        expect(page.get_by_role('menuitem',name='선택 모드',exact=True)).to_be_visible()
        page.keyboard.press('Escape')
        expect(page.get_by_role('menuitem')).to_be_hidden()
        expect(page.locator('[data-notice-select]').first).to_be_hidden()
        page.locator('.notice-feed-item').first.click(button='right')
        page.get_by_role('menuitem',name='선택 모드',exact=True).click()
        page.locator('.notice-feed-item').first.click(button='right')
        page.get_by_role('menuitem',name='선택 모드 종료',exact=True).click()
        expect(page.locator('[data-notice-select]').first).to_be_hidden()
        assert page.evaluate('window.deletedNoticeIds')==[]
        browser.close()


def test_mixed_selection_downloads_only_registry_rows_in_one_request():
    items=notices(1)+[
        {'kind':'registry','title':'미수집 A','source':'학교 공지','source_code':'main_notice','url':'https://school.test/a','collectable':True,'collection_scope':'notice'},
        {'kind':'registry','title':'미수집 B','source':'학과 공지','source_code':'cse_notice','url':'https://school.test/b','collectable':True,'collection_scope':'notice'},
    ]
    with sync_playwright() as p:
        browser=p.chromium.launch(executable_path=os.environ['KNU_EDITOR_TEST_CHROMIUM'])
        page=browser.new_page(viewport={'width':1280,'height':900})
        open_notices(page,items)
        page.get_by_role('checkbox',name='이 페이지의 공지 전체 선택').check()
        expect(page.locator('.notice-selected-count')).to_have_text('3개 선택')
        page.get_by_role('button',name='선택 다운로드',exact=True).click()
        expect(page.locator('.notice-selected-count')).to_have_text('1개 선택')
        assert page.evaluate('window.batchCollectRequests')==[{'items':[
            {'url':'https://school.test/a','source_code':'main_notice'},
            {'url':'https://school.test/b','source_code':'cse_notice'},
        ]}]
        expect(page.locator('[data-notice-select="1"]')).to_be_checked()
        expect(page.get_by_role('button',name='선택 다운로드',exact=True)).to_be_disabled()
        expect(page.get_by_role('button',name='선택 삭제',exact=True)).to_be_enabled()
        assert page.evaluate('window.deletedNoticeIds')==[]
        browser.close()


def test_rejected_batch_keeps_selection_and_can_be_retried():
    items=[{'kind':'registry','title':'미수집 공지','source':'학교 공지','source_code':'main_notice',
            'url':'https://school.test/a','collectable':True,'collection_scope':'notice'}]
    with sync_playwright() as p:
        browser=p.chromium.launch(executable_path=os.environ['KNU_EDITOR_TEST_CHROMIUM'])
        page=browser.new_page(viewport={'width':1280,'height':900})
        open_notices(page,items);page.evaluate('window.failBatchCollect=true')
        page.get_by_role('checkbox',name='이 페이지의 공지 전체 선택').check()
        page.get_by_role('button',name='선택 다운로드',exact=True).click()
        expect(page.locator('.toast.bad')).to_contain_text('이미 크롤링')
        expect(page.locator('[data-notice-select]')).to_be_checked()
        page.evaluate('window.failBatchCollect=false')
        page.get_by_role('button',name='선택 다운로드',exact=True).click()
        expect(page.locator('[data-notice-select]')).not_to_be_checked()
        assert len(page.evaluate('window.batchCollectRequests'))==2
        browser.close()
