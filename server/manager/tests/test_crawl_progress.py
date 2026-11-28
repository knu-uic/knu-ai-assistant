import os
import pytest
from playwright.sync_api import sync_playwright

@pytest.fixture
def page():
    with sync_playwright() as p:
        browser=p.chromium.launch(executable_path=os.environ['KNU_EDITOR_TEST_CHROMIUM'])
        page=browser.new_page();page.goto('http://127.0.0.1:5188/tests/crawl-progress.html')
        page.wait_for_function('window.normalize !== undefined')
        yield page
        browser.close()

@pytest.mark.parametrize('reverse',[False,True])
def test_completed_notice_never_appears_processing_due_to_duplicate_unknown_page(page,reverse):
    pages={'1':{'page':1,'notices':{'url':{'url':'url','status':'complete','document_id':42}}},
           'None':{'page':None,'notices':{'url':{'url':'url','status':'ready'}}}}
    if reverse:pages=dict(reversed(list(pages.items())))
    original={'status':'complete','processed':0,'saved':0,'discovered':1,'sources':{'main':{'pages':pages}}}
    actual=page.evaluate('value=>window.normalize(value)',original)
    assert (actual['processed'],actual['saved'],actual['discovered'])==(1,1,1)
    notices=list(actual['notices'].values())
    assert all('notices' not in p for p in actual['sources']['main']['pages'].values())
    assert len(notices)==1 and notices[0]['status']=='complete' and notices[0]['document_id']==42
    assert page.evaluate('value=>window.normalize(window.normalize(value))',original)==actual


def test_processing_different_notice_is_preserved(page):
    original={'status':'running','sources':{'main':{'pages':{'1':{'page':1,'notices':{
        'a':{'status':'complete'},'b':{'status':'refining'}}}}}}}
    actual=page.evaluate('value=>window.normalize(value)',original)
    assert actual['status']=='running' and actual['processed']==1 and actual['discovered']==2
    assert actual['notices']['b']['status']=='refining'


def test_url_keyed_format_is_used_directly_and_is_authoritative(page):
    original={'status':'running','sources':{'main':{'pages':{'1':{'page':1,'notices':{'url':{'status':'complete'}}}}}},
              'notices':{'url':{'url':'url','source_code':'main','page':2,'status':'processing'}}}
    actual=page.evaluate('value=>window.normalize(value)',original)
    assert len(actual['notices'])==1
    assert actual['notices']['url']['status']=='processing'
    assert 'page' not in actual['notices']['url']
    assert actual['processed']==0 and actual['discovered']==1
    assert 'notices' not in actual['sources']['main']['pages']['1']
