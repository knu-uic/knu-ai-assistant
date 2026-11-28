import json
import os
import pytest
from playwright.sync_api import sync_playwright,expect

@pytest.fixture
def ui():
    with sync_playwright() as p:
        browser=p.chromium.launch(executable_path=os.environ['KNU_EDITOR_TEST_CHROMIUM'])
        page=browser.new_page();errors=[];page.on('pageerror',lambda e:errors.append(str(e)))
        yield page
        browser.close();assert not errors

def rows():return [{'url':'notice-a','title':'공지 A','source':'cse_notice','status':'discovered','run':'','active':False,'stored':False},{'url':'notice-b','title':'공지 B','source':'cse_notice','status':'discovered','run':'','active':False,'stored':False}]
def setup(page,data):
    page.route('**/fixture/notices',lambda r:r.fulfill(content_type='application/json',body=json.dumps(data)))
    page.goto(os.getenv('KNU_EDITOR_TEST_URL','http://127.0.0.1:5188')+'/tests/notice-action.html')

def test_download_click_targets_one_notice_disables_repeat_and_shows_saved(ui):
    data=rows();calls=[]
    def collect(r):
        calls.append(r.request.post_data_json);data[0]['stored']=True;r.fulfill(body='{}')
    ui.route('**/fixture/collect',collect);setup(ui,data)
    ui.get_by_role('button',name='공지 수집',exact=True).first.click()
    expect(ui.get_by_role('button',name='저장된 공지 열기')).to_have_count(1)
    assert calls==[{'url':'notice-a','source_code':'cse_notice'}]
    expect(ui.get_by_role('button',name='공지 수집',exact=True)).to_have_count(1)
    ui.reload();expect(ui.get_by_role('button',name='저장된 공지 열기')).to_have_count(1)

def test_refresh_restores_processing_indicator_without_fake_percentage(ui):
    data=rows();data[0].update(status='refining',run='running',active=True);setup(ui,data)
    expect(ui.locator('button[aria-busy=true]')).to_be_disabled()
    expect(ui.get_by_role('progressbar')).to_have_attribute('aria-valuenow','1')
    expect(ui.locator('.notice-step')).to_have_count(4)
    expect(ui.locator('.notice-step.done')).to_have_count(1)
    expect(ui.locator('.notice-step-shine')).to_have_count(1)
    ui.reload();expect(ui.locator('button[aria-busy=true]')).to_be_disabled()
    assert '%' not in ui.locator('#notice-list').inner_text()
    data[0]['stored']=True;ui.evaluate('window.refreshNotices()')
    expect(ui.get_by_role('button',name='저장된 공지 열기')).to_have_count(1)

def test_failed_collection_returns_to_retry(ui):
    data=rows();data[0].update(status='failed',run='failed');setup(ui,data)
    ui.route('**/fixture/collect',lambda r:r.fulfill(status=503,body='{}'))
    ui.get_by_role('button',name='수집 다시 시도').click()
    expect(ui.locator('#error')).to_contain_text('수집 실패')
    expect(ui.get_by_role('button',name='수집 다시 시도')).to_be_enabled()
    expect(ui.get_by_role('button',name='저장된 공지 열기')).to_have_count(0)


def test_title_opens_original_without_collecting(ui):
    data=rows();setup(ui,data)
    ui.get_by_role('button',name='공지 A',exact=True).click()
    assert ui.evaluate('window.openedOriginal')=='notice-a'
    expect(ui.get_by_role('button',name='공지 수집',exact=True)).to_have_count(2)


def test_ring_advances_with_real_pipeline_stages_and_stops_on_completion(ui):
    data=rows();data[0].update(status='processing',run='running',active=True);setup(ui,data)
    for status,stage,completed in [('processing','본문 수집',0),('refining','LLM 정제 중',1),('refining','임베딩 생성 중',2),('refining','DB 저장 중',3)]:
        data[0].update(status=status,stage=stage);ui.evaluate('window.refreshNotices()')
        expect(ui.get_by_role('progressbar')).to_have_attribute('aria-valuenow',str(completed))
        expect(ui.locator('.notice-step.done')).to_have_count(completed)
        expect(ui.locator('.notice-step.active')).to_have_count(1)
    data[0]['stored']=True;ui.evaluate('window.refreshNotices()')
    expect(ui.get_by_role('progressbar')).to_have_count(0)
    expect(ui.locator('.notice-step-shine')).to_have_count(0)
    expect(ui.get_by_role('button',name='저장된 공지 열기')).to_have_count(1)


def test_curriculum_download_uses_its_department_source_instead_of_notice_url(ui):
    data=rows();data[0].update(title='컴퓨터공학과 교과과정표',source='cse_curriculum',collectable=False)
    calls=[]
    ui.route('**/fixture/source-collect',lambda r:(calls.append(r.request.post_data_json),r.fulfill(body='{}')))
    setup(ui,data)
    button=ui.get_by_role('button',name='공지 수집',exact=True).first
    expect(button).to_be_enabled();button.click()
    ui.wait_for_function('!document.querySelector("[data-collect-url] button").disabled')
    assert calls==[{'source_codes':['cse_curriculum']}]


def test_delete_cancel_keeps_saved_notice_and_never_sends_request(ui):
    data=rows();data[0]['stored']=True;calls=[]
    ui.route('**/fixture/delete/*',lambda r:(calls.append(r.request.url),r.fulfill(body='{}')))
    setup(ui,data);ui.on('dialog',lambda d:d.dismiss())
    ui.get_by_role('button',name='저장 데이터 삭제',exact=True).click()
    assert calls==[]
    expect(ui.get_by_role('button',name='저장된 공지 열기')).to_have_count(1)
    expect(ui.get_by_role('button',name='저장 데이터 삭제')).to_be_enabled()


def test_delete_success_returns_to_download_and_survives_refresh(ui):
    data=rows();data[0]['stored']=True;calls=[]
    def remove(r):
        calls.append((r.request.method,r.request.url));data[0]['stored']=False;r.fulfill(body='{}')
    ui.route('**/fixture/delete/*',remove);setup(ui,data);ui.on('dialog',lambda d:d.accept())
    ui.get_by_role('button',name='저장 데이터 삭제',exact=True).click()
    expect(ui.get_by_role('button',name='저장된 공지 열기')).to_have_count(0)
    expect(ui.get_by_role('button',name='공지 수집',exact=True)).to_have_count(2)
    assert len(calls)==1 and calls[0][0]=='DELETE'
    ui.reload();expect(ui.get_by_role('button',name='공지 수집',exact=True)).to_have_count(2)


def test_delete_failure_keeps_saved_notice_and_button_can_retry(ui):
    data=rows();data[0]['stored']=True
    ui.route('**/fixture/delete/*',lambda r:r.fulfill(status=409,body='작업 중'))
    setup(ui,data);ui.on('dialog',lambda d:d.accept())
    ui.get_by_role('button',name='저장 데이터 삭제',exact=True).click()
    expect(ui.locator('#error')).to_contain_text('삭제 실패')
    expect(ui.get_by_role('button',name='저장된 공지 열기')).to_have_count(1)
    expect(ui.get_by_role('button',name='저장 데이터 삭제')).to_be_enabled()
