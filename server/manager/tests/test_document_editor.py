"""Browser regressions. Run Vite then set KNU_EDITOR_TEST_URL if not port 5188."""
import os
from pathlib import Path
import pytest
from playwright.sync_api import sync_playwright, expect

@pytest.fixture
def page():
    with sync_playwright() as p:
        options={}
        browser_path=os.getenv('KNU_EDITOR_TEST_CHROMIUM')
        if browser_path:options['executable_path']=browser_path
        browser=p.chromium.launch(**options)
        page=browser.new_page(viewport={'width':1400,'height':1050})
        # Reproduce the WebView environment where native confirmation is unavailable.
        page.add_init_script("window.confirm=()=>{throw new Error('native confirm must not be called')}")
        errors=[];page.on('pageerror',lambda e:errors.append(str(e)))
        yield page,errors
        browser.close()
        assert errors==[]


def open_editor(page,approved=False):
    base=os.getenv('KNU_EDITOR_TEST_URL','http://127.0.0.1:5188')
    page.goto(base+'/tests/document-editor.html'+('?approved' if approved else ''))
    page.wait_for_function('window.ready')


def test_change_number_is_not_shown_as_publication_count(page):
    page,_=page;open_editor(page,True)
    assert page.locator('[data-status]').inner_text()=='변경 반영 완료'
    assert '게시본' not in page.locator('dialog').inner_text()
    assert '버전' not in page.locator('dialog').inner_text()


def test_clean_editor_closes_without_save(page):
    page,_=page;open_editor(page)
    page.locator('[data-close]').click()
    expect(page.locator('.document-editor-dialog')).to_have_count(0)
    assert page.evaluate('window.calls.filter(c=>c.method).length')==0


@pytest.mark.parametrize('escape',[False,True])
def test_dirty_editor_can_cancel_or_discard_without_save(page,escape):
    page,_=page;open_editor(page)
    page.locator('[data-title]').fill('아직 저장하지 않은 변경')
    if escape:page.keyboard.press('Escape')
    else:page.locator('[data-close]').click()
    assert page.locator('[data-discard]').is_visible()
    page.get_by_role('button',name='계속 편집',exact=True).click()
    assert page.locator('[data-discard]').is_hidden()
    assert page.locator('[data-title]').input_value()=='아직 저장하지 않은 변경'
    page.locator('[data-close]').click()
    page.get_by_role('button',name='변경사항 버리고 닫기',exact=True).click()
    expect(page.locator('.document-editor-dialog')).to_have_count(0)
    assert page.evaluate('window.calls.filter(c=>c.method).length')==0


def test_escape_cancels_discard_prompt_and_saved_editor_closes(page):
    page,_=page;open_editor(page)
    page.locator('[data-title]').fill('수정 제목')
    page.locator('[data-close]').click();page.keyboard.press('Escape')
    assert page.locator('[data-discard]').is_hidden()
    page.locator('[data-save]').click()
    assert page.locator('[data-status]').inner_text()=='초안 저장됨 · 아직 반영하지 않음'
    page.locator('[data-publish]').click()
    assert page.locator('[data-status]').inner_text()=='변경 반영 완료'
    page.locator('[data-close]').click()
    expect(page.locator('.document-editor-dialog')).to_have_count(0)



def test_metadata_rows_survive_add_remove_and_save(page):
    page,_=page;open_editor(page)
    page.locator('[data-posted]').fill('2026-10-06')
    page.locator('[data-choice="grades"][value="3"]').check()
    page.locator('[data-choice="grades"][value="4"]').check()
    assert page.locator('[data-scope="grade_scope"]').input_value()=='specified'
    page.locator('[data-add="periods"]').click()
    page.locator('[data-key="ends_on"]').fill('2026-10-23')
    page.locator('[data-key="inferred_year"]').check()
    page.locator('[data-save]').click()
    payload=page.evaluate("window.calls.find(c=>c.method==='PUT').body.notice_metadata")
    assert payload['posted_at']=='2026-10-06'
    assert payload['audience']['grades']==[3,4]
    assert payload['audience']['grade_scope']=='specified'
    assert 'audiences' not in payload
    assert payload['periods'][0]['inferred_year']
    page.locator('[data-publish]').click()
    page.locator('[data-close]').click()


def test_invalid_metadata_does_not_save(page):
    page,_=page;open_editor(page)
    page.locator('[data-add="periods"]').click()
    page.locator('[data-key="starts_on"]').fill('2026-10-23')
    page.locator('[data-key="ends_on"]').fill('2026-10-01')
    page.locator('[data-save]').click()
    expect(page.locator('[data-status]')).to_contain_text('일정의 시작일·종료일')
    assert page.evaluate("window.calls.filter(c=>c.method==='PUT').length")==0


def test_detail_metadata_shows_evidence_and_escapes_values(page):
    page,_=page;open_editor(page)
    page.evaluate('''async()=>{
      const {noticeMetadataMarkup}=await import('/src/notice-metadata.ts');
      const el=document.createElement('div');el.id='metadata-preview';
      el.innerHTML=noticeMetadataMarkup({audiences:[{kind:'grade',value:'3학년 <img src=x onerror=alert(1)>',source_text:'3학년 대상',confidence:.9}],periods:[{kind:'application',ends_on:'2026-10-23',inferred_year:true}],application:{method:'온라인 신청',evidence:{method:'온라인 접수'}}});
      document.querySelector('dialog').append(el);
    }''')
    preview=page.locator('#metadata-preview')
    expect(preview).to_contain_text('3학년 대상')
    expect(preview).to_contain_text('2026-10-23')
    expect(preview).to_contain_text('연도 추정')
    expect(preview).not_to_contain_text('온라인 접수')
    expect(preview).not_to_contain_text('신청·참여 정보')
    assert preview.locator('img').count()==0



def test_all_grades_and_unspecified_are_distinct(page):
    page,_=page;open_editor(page)
    page.locator('[data-choice="grades"][value="3"]').check()
    page.locator('[data-scope="grade_scope"]').select_option('all')
    assert not page.locator('[data-choice="grades"][value="3"]').is_checked()
    page.locator('[data-save]').click()
    value=page.evaluate("window.calls.filter(c=>c.method==='PUT').at(-1).body.notice_metadata.audience")
    assert value['grade_scope']=='all' and value['grades']==[]
    page.locator('[data-scope="grade_scope"]').select_option('all')
    page.locator('[data-save]').click()
    value=page.evaluate("window.calls.filter(c=>c.method==='PUT').at(-1).body.notice_metadata.audience")
    assert value['grade_scope']=='all' and value['grades']==[]


def test_scopes_match_sql_all_or_specified_only(page):
    page,_=page;open_editor(page)
    assert page.locator('[data-eligibility],[data-unresolved]').count()==0
    assert page.locator('[data-scope="department_scope"] option').evaluate_all('(options)=>options.map(o=>o.value)')==['all','specified']
    assert page.locator('[data-scope="department_scope"]').input_value()=='all'


def test_student_level_choices_do_not_imply_enrollment(page):
    page,_=page;open_editor(page)
    page.locator('[data-choice="student_levels"][value="undergraduate"]').check()
    page.locator('[data-choice="student_levels"][value="graduate"]').check()
    assert page.locator('[data-scope="enrollment_scope"]').input_value()=='all'
    page.locator('[data-save]').click()
    value=page.evaluate("window.calls.filter(c=>c.method==='PUT').at(-1).body.notice_metadata.audience")
    assert value['student_level_scope']=='specified' and value['student_levels']==['undergraduate','graduate']
    assert value['enrollment_scope']=='all' and value['enrollment_statuses']==[]
    page.locator('[data-choice="enrollment_statuses"][value="on_leave"]').check()
    page.locator('[data-save]').click()
    value=page.evaluate("window.calls.filter(c=>c.method==='PUT').at(-1).body.notice_metadata.audience")
    assert value['student_levels']==['undergraduate','graduate'] and value['enrollment_statuses']==['on_leave']


@pytest.mark.parametrize('canonical',[False,True])
def test_student_levels_grouped_once_without_confidence(page,canonical):
    page,_=page;open_editor(page)
    page.evaluate('''async(canonical)=>{
      const {noticeMetadataMarkup}=await import('/src/notice-metadata.ts');
      const source='충남 지역 대학 학부생 및 대학원생을 모집하오니';
      const row={source_text:source,confidence:1};
      const n=canonical?{audience:{student_level_scope:'specified',student_levels:['graduate','undergraduate'],evidence:[{field:'student_levels',...row},{field:'student_levels',...row}]}}:{audiences:[{kind:'student_level',value:'대학원생',...row},{kind:'student_level',value:'학부생',...row}]};
      const el=document.createElement('div');el.id='grouped-preview';el.innerHTML=noticeMetadataMarkup(n);document.querySelector('dialog').append(el);
    }''',canonical)
    preview=page.locator('#grouped-preview')
    group=preview.locator('[data-audience-field="student_levels"]')
    expect(group).to_have_count(1)
    expect(group).to_contain_text('학부생, 대학원생')
    assert group.inner_text().count('충남 지역 대학 학부생 및 대학원생을 모집하오니')==1
    assert '신뢰도' not in preview.inner_text()


def test_editor_preserves_loaded_notice_metadata_during_body_only_edit(page):
    page,_=page
    base=os.getenv('KNU_EDITOR_TEST_URL','http://127.0.0.1:5188')
    page.goto(base+'/tests/document-editor.html?populated')
    page.wait_for_function('window.ready')
    assert page.locator('[data-choice="student_levels"][value="undergraduate"]').is_checked()
    assert page.locator('[data-choice="student_levels"][value="graduate"]').is_checked()
    assert page.locator('[data-scope="student_level_scope"]').input_value()=='specified'
    assert page.locator('[data-scope="enrollment_scope"]').input_value()=='all'
    assert page.locator('[data-posted]').input_value()=='2026-09-29'
    assert page.locator('[data-key="starts_on"]').input_value()=='2026-09-29'
    assert page.locator('[data-app],[data-evidence]').count()==0
    page.locator('[data-title]').fill('본문만 수정하는 공지')
    page.locator('[data-save]').click()
    payload=page.evaluate("window.calls.filter(c=>c.method==='PUT').at(-1).body.notice_metadata")
    assert set(payload['audience']['student_levels'])=={'undergraduate','graduate'}
    assert payload['audience']['student_level_scope']=='specified'
    assert payload['audience']['enrollment_statuses']==[]
    assert payload['periods'][0]['starts_on']=='2026-09-29'
    assert 'application' not in payload


def test_outdated_editor_api_cannot_open_empty_form_or_overwrite_metadata(page):
    page,_=page
    base=os.getenv('KNU_EDITOR_TEST_URL','http://127.0.0.1:5188')
    page.goto(base+'/tests/document-editor.html?missing-metadata')
    page.wait_for_function('window.ready')
    assert '메타데이터를 불러오지 못했습니다' in page.evaluate('window.editorError')
    assert page.locator('.document-editor-dialog').count()==0
    assert page.evaluate('window.calls.filter(c=>c.method).length')==0


def test_department_board_is_preselected_and_locked_in_editor(page):
    page,_=page;open_editor(page)
    page.locator('[data-close]').click()
    page.evaluate('''async()=>{
      const {openDocumentEditor}=await import('/src/document-editor.ts');
      const audience={grade_scope:'all',grades:[],department_scope:'all',department_codes:[],student_level_scope:'all',student_levels:[],enrollment_scope:'all',enrollment_statuses:[],evidence:[]};
      const state={document_type:'notice',source_department:'경영학과',version:0,published_version:null,status:'unmodified',source_token:'0'.repeat(64),draft:{title:'상담신청',summary:'',body_html:'본문',assets:[],notice_metadata:{posted_at:null,periods:[],audience}}};
      await openDocumentEditor(32,async()=>structuredClone(state),()=>{});
    }''')
    expect(page.locator('[data-scope="department_scope"]')).to_have_value('specified')
    expect(page.locator('[data-scope="department_scope"]')).to_be_disabled()
    expect(page.locator('[data-choice="department_codes"][value="business"]')).to_be_checked()
    expect(page.locator('[data-choice="department_codes"][value="business"]')).to_be_disabled()
    expect(page.locator('[data-scope="grade_scope"]')).to_have_value('all')


def test_source_blocks_survive_visual_edit_and_save(page):
    page,_=page
    base=os.getenv('KNU_EDITOR_TEST_URL','http://127.0.0.1:5188')
    page.goto(base+'/tests/document-editor.html?source-blocks')
    page.wait_for_function('window.ready')
    expect(page.locator('.source-image-reference')).to_have_text('원본 이미지 · 그림 1')
    page.locator('.visual-document-editor p').last.click()
    page.keyboard.press('End');page.keyboard.insert_text(' 수정')
    page.locator('[data-save]').click()
    saved=page.evaluate('window.calls.filter(c=>c.method==="PUT").at(-1).body.body_editor')
    blocks=saved['content']
    assert blocks[0]['attrs']['source']['page_number']==2
    assert blocks[1]['attrs']['block_id']=='image-1'
    assert blocks[1]['attrs']['image']['sha256']=='a'*64
    assert blocks[0]['content'][0]['text']=='앞 원문'
    assert '수정' in blocks[2]['content'][0]['text']


def test_regular_cell_can_split_into_rows_and_columns_and_undo(page):
    page,_=page;open_editor(page)
    page.locator('.tiptap td').first.click()
    page.get_by_role('button',name='셀 나누기',exact=True).click()
    popup=page.locator('.editor-cell-split')
    expect(popup).to_be_visible()
    popup.locator('[name=rows]').fill('2')
    popup.locator('[name=columns]').fill('2')
    popup.get_by_role('button',name='나누기',exact=True).click()
    expect(popup).to_have_count(0)
    expect(page.locator('.tiptap td,.tiptap th')).to_have_count(8)
    expect(page.locator('.tiptap th')).to_have_attribute('colspan','3')
    expect(page.locator('.tiptap td[rowspan="2"]')).to_contain_text('학점')
    page.get_by_role('button',name='실행 취소',exact=True).click()
    expect(page.locator('.tiptap td,.tiptap th')).to_have_count(5)
    page.get_by_role('button',name='다시 실행',exact=True).click()
    expect(page.locator('.tiptap td,.tiptap th')).to_have_count(8)
    page.locator('[data-save]').click()
    table=page.evaluate('window.calls.filter(c=>c.method==="PUT").at(-1).body.body_editor.content.find(n=>n.type==="table")')
    # The split is a complete nonoverlapping grid, including unchanged neighbours.
    occupied=set()
    for r,row in enumerate(table['content']):
        c=0
        for cell in row['content']:
            while (r,c) in occupied:c+=1
            attrs=cell.get('attrs',{})
            slots={(rr,cc) for rr in range(r,r+attrs.get('rowspan',1)) for cc in range(c,c+attrs.get('colspan',1))}
            assert not occupied & slots
            occupied |= slots
            c+=attrs.get('colspan',1)
    assert occupied=={(r,c) for r in range(4) for c in range(3)}


def test_merged_cell_split_and_cancel_preserve_content(page):
    page,_=page;open_editor(page)
    page.locator('.tiptap th').click()
    before_cancel=page.locator('[data-status]').inner_text()
    page.get_by_role('button',name='셀 나누기',exact=True).click()
    page.locator('.editor-cell-split').get_by_role('button',name='취소',exact=True).click()
    expect(page.locator('.tiptap th')).to_have_attribute('colspan','2')
    expect(page.locator('[data-status]')).to_have_text(before_cancel)
    page.get_by_role('button',name='셀 나누기',exact=True).click()
    page.locator('.editor-cell-split').get_by_role('button',name='나누기',exact=True).click()
    expect(page.locator('.tiptap th')).to_have_count(2)
    assert page.locator('.tiptap th').all_text_contents()==['교직과목','']



def test_curriculum_has_intake_fields_without_notice_metadata_or_summary(page):
    page,_=page
    base=os.getenv('KNU_EDITOR_TEST_URL','http://127.0.0.1:5188')
    page.goto(base+'/tests/document-editor.html?curriculum')
    page.wait_for_function('window.ready')
    expect(page.locator('.editor-settings-heading')).to_contain_text('교육과정 설정')
    expect(page.locator('.editor-source-department strong')).to_have_text('컴퓨터공학과')
    expect(page.locator('[data-notice-metadata],[data-summary],[data-posted],[data-scope]')).to_have_count(0)
    expect(page.locator('[data-start]')).to_have_value('2026')
    page.locator('[data-end]').fill('2030')
    page.locator('[data-save]').click()
    payload=page.evaluate("window.calls.filter(c=>c.method==='PUT').at(-1).body")
    assert payload['curriculum']=={'admission_year_start':2026,'admission_year_end':2030,'admission_type':'freshman'}
    assert 'notice_metadata' not in payload and 'summary' not in payload
    page.locator('[data-publish]').click()
    expect(page.locator('[data-status]')).to_have_text('변경 반영 완료')
