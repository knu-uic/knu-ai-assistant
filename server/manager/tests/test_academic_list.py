import json,os
from urllib.parse import urlsplit,parse_qs
import pytest
from playwright.sync_api import sync_playwright,expect

@pytest.fixture
def page():
    with sync_playwright() as p:
        browser=p.chromium.launch(executable_path=os.environ['KNU_EDITOR_TEST_CHROMIUM'])
        page=browser.new_page(viewport={'width':1100,'height':900});errors=[]
        page.on('pageerror',lambda error:errors.append(str(error)))
        page.goto(os.getenv('KNU_EDITOR_TEST_URL','http://localhost:1421')+'/tests/academic-list.html');page.wait_for_function('window.ready')
        yield page
        browser.close();assert not errors

def document(index,year,code='cse_curriculum',source='컴퓨터공학과 교과과정표'):
    return {'kind':'stored','id':index,'title':f'{source} ({year}학년도 입학자 적용)','source':source,'source_code':code,'url':f'https://school.test/{code}/{index}','body_content':f'{year} 교육과정 내용','assets':[]}

def rows():
    items=[document(i+1,y) for i,y in enumerate(['2011~2014','2015','2016','2017~2020','2021~2024','2025','2026'])]
    items[0]['assets']=[{'kind':'attachment_pdf','source_url':'https://school.test/all.pdf','filename':'2011~2026.pdf'}]
    return items

def serve(page,data):
    calls=[]
    def reply(route):
        path=urlsplit(route.request.url).path
        if not path.endswith('/feed'):
            item=next(item for item in data if item.get('id')==int(path.rsplit('/',1)[-1]))
            route.fulfill(content_type='application/json',body=json.dumps(item));return
        q=parse_qs(urlsplit(route.request.url).query);offset=int(q.get('offset',['0'])[0]);limit=int(q.get('limit',['10'])[0]);calls.append((offset,limit))
        items=[item for item in data if (not q.get('source_code') or item['source_code']==q['source_code'][0]) and (not q.get('q') or q['q'][0] in item['title'])]
        route.fulfill(content_type='application/json',body=json.dumps({'total':len(items),'items':items[offset:offset+limit]}))
    page.route('**/notices/*',reply);return calls

def test_one_list_entry_opens_detail_with_latest_year_and_shared_original(page):
    serve(page,rows());page.evaluate('window.loadList()')
    expect(page.locator('#count')).to_have_text('자료 1개 · 저장 문서 7개')
    expect(page.locator('#notice-list [data-academic-delete]')).to_have_count(1)
    expect(page.locator('#notice-list .notice-feed-item')).to_have_count(1)
    expect(page.get_by_role('button',name='상세 보기',exact=True)).to_have_count(0)
    expect(page.get_by_role('button',name='저장된 공지 열기',exact=True)).to_have_count(1)
    expect(page.locator('[aria-expanded]')).to_have_count(0)
    expect(page.locator('#notice-list [data-notice-delete]')).to_have_count(0)
    page.get_by_role('button',name='컴퓨터공학과 교과과정표',exact=True).click()
    expect(page.locator('#curriculum-year')).to_have_value('7')
    expect(page.locator('#curriculum-year option')).to_have_count(7)
    expect(page.locator('.stored-body')).to_have_text('2026 교육과정 내용')
    expect(page.locator('[data-external-url]')).to_have_attribute('data-external-url','https://school.test/all.pdf')

def test_groups_are_complete_before_pagination_and_departments_stay_separate(page):
    data=[document(i+1,1900+i) for i in range(107)]+[document(200,2026,'business_curriculum','경영학과 교과과정표'),document(201,2026,'scholarship','장학안내')]
    calls=serve(page,data);page.evaluate("window.loadList('',1,1)")
    assert calls==[(0,100),(100,100)]
    assert page.evaluate('window.feed.total')==3
    assert page.evaluate('window.feed.groups[0].items.length')==107
    page.evaluate("window.loadList('',2,1)")
    expect(page.locator('#notice-list')).to_contain_text('경영학과')
    page.evaluate("window.loadList('',3,1)")
    expect(page.locator('[data-academic-detail]')).to_have_count(0)
    expect(page.locator('#notice-list')).to_contain_text('장학안내')

def test_detail_years_are_not_limited_by_list_search(page):
    serve(page,rows()+[document(20,2026,'business_curriculum','경영학과 교과과정표')])
    page.evaluate("window.loadList('q=2026&source_code=cse_curriculum')")
    assert page.evaluate('window.feed.items.length')==1
    page.get_by_role('button',name='컴퓨터공학과 교과과정표',exact=True).click()
    expect(page.locator('#curriculum-year option')).to_have_count(7)
    expect(page.locator('#body')).not_to_contain_text('경영학과')

def test_switching_year_changes_body_edit_and_delete_target(page):
    serve(page,rows());page.evaluate('window.loadList()');page.get_by_role('button',name='컴퓨터공학과 교과과정표',exact=True).click()
    page.locator('#curriculum-year').select_option('5')
    expect(page.locator('.stored-body')).to_have_text('2021~2024 교육과정 내용')
    expect(page.locator('#curriculum-year option:checked')).to_have_text('2021~2024학년도 입학자 적용')
    page.locator('#edit').click();assert page.evaluate('window.editedDocument')==5
    page.locator('[data-notice-delete="5"]').click();page.wait_for_function('window.deletedDocument===5')
    expect(page.locator('[data-external-url]')).to_have_count(1)

def test_uncollected_source_retains_one_download_button(page):
    serve(page,[{'kind':'registry','title':'컴퓨터공학과 교과과정표','source':'컴퓨터공학과 교과과정표','source_code':'cse_curriculum','url':'https://school.test/curriculum','status':'discovered'}])
    page.evaluate('window.loadList()')
    expect(page.get_by_role('button',name='공지 수집',exact=True)).to_have_count(1)
    page.get_by_role('button',name='공지 수집',exact=True).click()
    page.wait_for_function('window.collected?.scope==="source"')


def test_saved_checkmark_opens_same_curriculum_detail(page):
    serve(page,rows());page.evaluate('window.loadList()')
    page.get_by_role('button',name='저장된 공지 열기',exact=True).click()
    expect(page.locator('#curriculum-year')).to_have_value('7')


def test_list_delete_targets_whole_source_and_can_be_cancelled(page):
    serve(page,rows());page.evaluate('window.loadList()')
    page.evaluate('window.confirmDelete=false')
    page.get_by_role('button',name='저장 데이터 삭제',exact=True).click()
    assert page.evaluate('window.deletedSource') is None
    page.evaluate('window.confirmDelete=true')
    page.get_by_role('button',name='저장 데이터 삭제',exact=True).click()
    page.wait_for_function('window.deletedSource==="cse_curriculum"')
    assert page.evaluate('window.deletedDocument') is None


def test_deleted_year_registry_rows_still_show_one_source_row(page):
    serve(page,[{**item,'id':None,'kind':'registry','status':'discovered'} for item in rows()])
    page.evaluate('window.loadList()')
    expect(page.locator('#notice-list .notice-feed-item')).to_have_count(1)
    expect(page.get_by_role('button',name='공지 수집',exact=True)).to_have_count(1)
