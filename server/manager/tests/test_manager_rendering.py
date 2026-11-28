import json,os,re
from pathlib import Path
import pytest
from playwright.sync_api import sync_playwright,expect

@pytest.fixture
def ui():
    with sync_playwright() as p:
        browser=p.chromium.launch(executable_path=os.environ['KNU_EDITOR_TEST_CHROMIUM'])
        page=browser.new_page();errors=[];page.on('pageerror',lambda e:errors.append(str(e)))
        page.goto(os.getenv('KNU_EDITOR_TEST_URL','http://127.0.0.1:5188')+'/tests/manager-rendering.html')
        page.wait_for_selector('[data-notice-delete]')
        yield page
        browser.close();assert not errors

@pytest.mark.parametrize('width',[1000,390])
def test_actions_are_at_right_edge_in_delete_then_check_order(ui,width):
    ui.set_viewport_size({'width':width,'height':900})
    row=ui.locator('.notice-feed-title').bounding_box()
    group=ui.locator('.stored-notice-actions').bounding_box()
    delete=ui.get_by_role('button',name='저장 데이터 삭제').bounding_box()
    saved=ui.get_by_role('button',name='저장된 공지 열기').bounding_box()
    assert abs(group['x']+group['width']-(row['x']+row['width']))<2
    assert delete['x']<saved['x'] and abs(delete['y']-saved['y'])<2
    assert group['width']<110


def test_canonical_excel_preview_displays_table_not_html_code(ui):
    preview='<table>'+''.join(f'<tr><td>과목 {n}</td><td>{n}</td></tr>' for n in range(12))+'</table>'
    asset={'kind':'attachment_xlsx','extra':{'document':{'content_format':'blocks'}},'preview_html':preview}
    ui.evaluate('a=>window.renderAttachment(a)',asset)
    expect(ui.locator('#attachment .attachment-markdown table')).to_have_count(1)
    assert ui.locator('#attachment td').count()==24
    assert '<table' not in ui.locator('#attachment').inner_text()


def test_excel_merged_cells_survive_display_and_unsafe_content_is_removed(ui):
    ui.evaluate('a=>window.renderAttachment(a)',{'kind':'attachment_xlsx','extra':{'document':{'content_format':'blocks'}},'preview_html':'<table><tr><td rowspan="2">학과</td><td>컴퓨터공학과<img src=x onerror="window.injected=1"></td></tr><tr><td colspan="2">3학년</td></tr></table><script>window.injected=1</script>'})
    expect(ui.locator('.attachment-markdown td[rowspan="2"]')).to_have_text('학과')
    expect(ui.locator('.attachment-markdown td[colspan="2"]')).to_have_text('3학년')
    assert ui.locator('.attachment-markdown script,.attachment-markdown img').count()==0
    assert ui.evaluate('window.injected') is None


def test_unstructured_legacy_html_is_not_interpreted(ui):
    ui.evaluate('a=>window.renderAttachment(a)',{'kind':'attachment_xlsx','extracted_text':'<table><tr><td>old</td></tr></table>'})
    assert ui.locator('#attachment table').count()==0
    expect(ui.locator('#attachment')).to_contain_text('정제된 문서 블록이 없습니다.')
