import copy
import json
import os
from datetime import datetime,timezone
import pytest
from playwright.sync_api import sync_playwright,expect

CATALOG=[{'code':'n1','name':'본부 공지','source_kind':'notice'},{'code':'n2','name':'학과 공지','source_kind':'notice'},{'code':'a1','name':'학사정보','source_kind':'academic'}]


def snapshot(kind='notice',status='running'):
    return {'id':'durable-job','source_kind':kind,'status':status,'started_at':datetime.now(timezone.utc).isoformat(),
        'sources_total':1,'sources_completed':0,'sources_failed':0,'pages_completed':12,'pages_total':30,'notices':148,'new':22,
        'sources':[{'code':'a1' if kind=='academic' else 'n1','name':'학사정보' if kind=='academic' else '본부 공지','status':'running','pages_completed':12,'pages_total':30,'notices':148,'new':22}],
        'supported_sources':CATALOG}


@pytest.fixture
def browser_page():
    with sync_playwright() as p:
        executable=os.getenv('KNU_EDITOR_TEST_CHROMIUM')
        browser=p.chromium.launch(**({'executable_path':executable} if executable else {}))
        page=browser.new_page(viewport={'width':1250,'height':850})
        errors=[];page.on('pageerror',lambda e:errors.append(str(e)))
        yield page
        browser.close();assert errors==[]


def connect(page,state,posts):
    def route(r):
        if r.request.method=='POST':
            payload=r.request.post_data_json;posts.append(payload)
            state.clear();state.update(snapshot(payload['source_kind']))
        r.fulfill(status=202 if r.request.method=='POST' else 200,content_type='application/json',body=json.dumps(state))
    page.route('**/api/admin/notices/sync-list',route)


def open_page(page,kind='notice'):
    page.goto(os.getenv('KNU_EDITOR_TEST_URL','http://127.0.0.1:5188')+'/tests/list-sync.html?kind='+kind)


def test_running_counts_and_button_are_restored_after_refresh(browser_page):
    page=browser_page;state=snapshot();posts=[];connect(page,state,posts);open_page(page)
    expect(page.locator('#sync')).to_have_text('공지 목록 동기화 중…')
    expect(page.locator('#sync')).to_be_disabled()
    expect(page.locator('.list-sync-progress')).to_contain_text('목록 148건 확인')
    expect(page.locator('.list-sync-progress')).to_contain_text('12 / 30페이지')
    page.reload()
    expect(page.locator('#sync')).to_have_text('공지 목록 동기화 중…')
    expect(page.locator('#sync')).to_be_disabled()
    expect(page.locator('.list-sync-progress')).to_contain_text('신규 22건')
    assert posts==[]


@pytest.mark.parametrize('kind,source',[('notice','n2'),('academic','a1')])
def test_current_screen_and_selected_source_are_sent_to_server(browser_page,kind,source):
    page=browser_page;state={'status':'idle','sources':[],'supported_sources':CATALOG};posts=[];connect(page,state,posts);open_page(page,kind)
    expect(page.locator('#sync')).to_be_enabled();page.locator('#source').select_option(source)
    page.locator('#sync').click()
    expect(page.locator('#sync')).to_be_disabled()
    assert posts==[{'source_kind':kind,'source_codes':[source],'force_full':False}]
    page.reload();expect(page.locator('#sync')).to_be_disabled()
    expect(page.locator('.list-sync-progress')).to_contain_text('대학생활' if kind=='academic' else '공지')


def test_partial_failure_keeps_counts_and_error_visible(browser_page):
    page=browser_page;state=snapshot(status='partial');state['sources_failed']=1;state['sources'][0].update(status='failed',error='원본 사이트 연결 실패');posts=[]
    connect(page,state,posts);open_page(page)
    expect(page.locator('#sync')).to_be_enabled()
    expect(page.locator('.list-sync-progress')).to_contain_text('일부 소스 실패')
    expect(page.locator('.list-sync-progress')).to_contain_text('목록 148건 확인')
    expect(page.locator('.list-sync-progress')).to_contain_text('원본 사이트 연결 실패')


def test_completed_result_is_compact_can_close_and_remembers_after_reload(browser_page):
    page=browser_page;state=snapshot(status='complete');state['pages_skipped']=18;posts=[]
    connect(page,state,posts);open_page(page)
    expect(page.get_by_role('button',name='펼치기',exact=True)).to_be_visible()
    expect(page.locator('.list-sync-source')).to_have_count(0)
    expect(page.locator('.list-sync-progress')).to_contain_text('기존 목록 18페이지 생략')
    page.get_by_role('button',name='펼치기',exact=True).click()
    expect(page.locator('.list-sync-source')).to_have_count(1)
    page.get_by_role('button',name='축소',exact=True).click()
    expect(page.locator('.list-sync-source')).to_have_count(0)
    page.get_by_role('button',name='닫기',exact=True).click()
    expect(page.locator('.list-sync-progress')).to_be_hidden()
    page.reload();expect(page.get_by_role('button',name='최근 동기화 결과',exact=True)).to_be_visible()
    expect(page.locator('.list-sync-progress')).to_be_hidden()
    page.get_by_role('button',name='최근 동기화 결과',exact=True).click()
    expect(page.locator('.list-sync-source')).to_have_count(1)
    assert posts==[]


def test_running_panel_can_hide_without_stopping_job(browser_page):
    page=browser_page;state=snapshot();posts=[];connect(page,state,posts);open_page(page)
    expect(page.locator('.list-sync-source')).to_have_count(1)
    page.get_by_role('button',name='축소',exact=True).click()
    expect(page.locator('.list-sync-source')).to_have_count(0)
    page.get_by_role('button',name='닫기',exact=True).click()
    expect(page.locator('.list-sync-progress')).to_be_hidden()
    expect(page.locator('#sync')).to_be_disabled()
    page.get_by_role('button',name='동기화 진행 보기',exact=True).click()
    expect(page.locator('.list-sync-source')).to_have_count(1)
    assert state['status']=='running' and posts==[]


def test_completion_automatically_collapses_previous_running_panel(browser_page):
    page=browser_page;state=snapshot();posts=[];connect(page,state,posts);open_page(page)
    expect(page.locator('.list-sync-source')).to_have_count(1)
    state['status']='complete';state['sources'][0]['status']='complete'
    expect(page.get_by_role('button',name='펼치기',exact=True)).to_be_visible(timeout=5000)
    expect(page.locator('.list-sync-source')).to_have_count(0)
    expect(page.locator('#sync')).to_be_enabled()


def test_removed_rescan_and_scope_controls_do_not_force_a_full_scan(browser_page):
    page=browser_page;state={'status':'idle','sources':[],'supported_sources':CATALOG};posts=[]
    connect(page,state,posts);open_page(page)
    expect(page.locator('#sync')).to_be_enabled()
    expect(page.get_by_role('checkbox',name='전체 목록 다시 확인')).to_have_count(0)
    expect(page.locator('.list-sync-scope,.list-sync-full')).to_have_count(0)
    page.locator('#sync').click()
    expect(page.locator('#sync')).to_be_disabled()
    assert posts==[{'source_kind':'notice','source_codes':[],'force_full':False}]
