import httpx
import pytest
import io

from embedding.embed import chunk_text, prepare_document_chunks
from embedding.ollama import OllamaEmbeddings
from embedding.search_inputs import _block_projections
from extractors.atomic_blocks import atomic_ranges, chunk_ranges
from extractors.source_document import build_document
from office_engine.blocks import build, table_from_html


TABLE = ('<table><tr><td rowspan="2">대상</td><td>졸업자</td><td>졸업예정자</td></tr>'
         + ''.join(f'<tr><td>항목{i}</td><td>{i}명</td><td>{i+1}명</td></tr>' for i in range(30))
         + '</table>')


def test_paragraph_merging_preserves_sections_table_rows_and_source_offsets():
    body = build([
        {'kind': 'text', 'text': '신청 안내', 'text_role': 'heading'},
        {'kind': 'text', 'text': '아래 순서로 등록합니다.', 'text_role': 'paragraph', 'section_id': 1},
        {'kind': 'text', 'text': '포털에서 신청서를 제출하세요.' * 8, 'text_role': 'paragraph', 'section_id': 1},
        {'kind': 'table', 'table': table_from_html('<table><tr><th>항목</th></tr><tr><td>신청</td></tr></table>')},
        {'kind': 'text', 'text': '등록 마감일입니다.', 'text_role': 'paragraph', 'section_id': 1},
        {'kind': 'text', 'text': '다음 섹션 첫 문단입니다.', 'text_role': 'paragraph', 'section_id': 2},
    ])
    separate = prepare_document_chunks('공지', body, chunk_size=420, chunk_overlap=0, paragraph_min_chars=0)
    merged = prepare_document_chunks('공지', body, chunk_size=420, chunk_overlap=0, paragraph_min_chars=100)
    assert len(separate) == len(merged) + 1
    assert [p for chunk in separate for p in _block_projections(chunk) if p['source']['kind'] == 'table_row'] == [
        p for chunk in merged for p in _block_projections(chunk) if p['source']['kind'] == 'table_row']
    joined = [chunk for chunk in merged if chunk[4].get('search_unit') == 'merged_paragraphs']
    assert len(joined) == 1
    chunk = joined[0]
    segments = _block_projections(chunk)
    assert len(segments) == 1 and segments[0]['embedding_text'] == chunk[1]
    offset = chunk[4]['content_offset']
    for source in chunk[4]['spans']:
        assert chunk[1][offset + source['start']:offset + source['end']] == body['text'][source['source_start']:source['source_end']]


def test_paragraph_mode_uses_sentence_boundaries_and_keeps_plain_text_list_gaps():
    sentence = '가' * 240 + '.'
    oversized = '나' * 430 + '。'
    chunks = prepare_document_chunks('', sentence+' '+oversized+'\n\n3등 강아지\n \n5등 사자',
                                     chunk_size=420, chunk_overlap=0, paragraph_min_chars=0)
    assert [chunk[1] for chunk in chunks] == [sentence, oversized, '3등 강아지', '5등 사자']


def test_plain_web_body_merges_short_adjacent_paragraphs_without_section_metadata():
    evidence = '2. 전과생\n\n2.3.(화) 오후 5시'
    long_paragraph = '가' * 390
    text = evidence + '\n\n' + long_paragraph + '\n\n' + '다른 안내'
    body = build([{'kind': 'text', 'text': text}])
    for source in (body, text):
        chunks = prepare_document_chunks('', source, chunk_size=420, chunk_overlap=0, paragraph_min_chars=100)
        assert [chunk[1] for chunk in chunks] == [evidence + '\n\n' + long_paragraph, '다른 안내']
        assert [part['embedding_text'] for part in _block_projections(chunks[0])] == [chunks[0][1]]

    over_limit = '가' * 99 + '\n\n' + '나' * 320
    chunks = prepare_document_chunks('', over_limit, chunk_size=420, chunk_overlap=0, paragraph_min_chars=100)
    assert [len(chunk[1]) for chunk in chunks] == [99, 320]


def test_presentation_packs_slide_prose_without_crossing_slides_or_table_rows():
    first = '가' * 200
    second = '나' * 200
    last = '다' * 40
    presentation = build([
        {'kind': 'text', 'text': '안내', 'text_role': 'heading', 'slide_number': 1},
        {'kind': 'text', 'text': '접수 일정', 'text_role': 'paragraph', 'section_id': 1, 'slide_number': 1},
        {'kind': 'table', 'table': table_from_html('<table><tr><th>신청자</th></tr><tr><td>재학생</td></tr></table>'),
         'slide_number': 1},
        {'kind': 'text', 'text': first, 'text_role': 'paragraph', 'section_id': 2, 'slide_number': 2},
        {'kind': 'text', 'text': second, 'text_role': 'paragraph', 'section_id': 3, 'slide_number': 2},
        {'kind': 'text', 'text': last, 'text_role': 'paragraph', 'section_id': 3, 'slide_number': 2},
    ], filename='안내.pptx')
    attachment = [{'name': '안내.pptx', 'document': presentation}]
    chunks = prepare_document_chunks('', '', attachment, chunk_size=420, chunk_overlap=0, paragraph_min_chars=100)
    prose = [chunk for chunk in chunks if chunk[4].get('search_unit') == 'slide_text']
    assert [(chunk[4]['slide_number'], chunk[1]) for chunk in prose] == [
        (1, '안내\n\n접수 일정'), (2, first + '\n\n' + second), (2, last)]
    assert all([part['embedding_text'] for part in _block_projections(chunk)] == [chunk[1]] for chunk in prose)
    assert [part['content'] for chunk in chunks for part in _block_projections(chunk)
            if part['source']['kind'] == 'table_row'] == ['신청자', '재학생']


def test_explicit_ocr_list_uses_layout_and_splits_only_at_item_boundaries():
    from parsers.mineru_layout import list_blocks, text_structure

    first = '1등 ' + '곰' * 240
    second = '5등 ' + '사자' * 120
    children = [{'type': 'text', 'bbox': [0.1, 0.2, 0.9, 0.3], 'content': first},
                {'type': 'text', 'bbox': [0.1, 0.5, 0.9, 0.6], 'content': second}]
    assert list_blocks(children) == children
    grouped, = list_blocks([{'type': 'list', 'bbox': [0, 0, 1, 1]}, *children])
    body = build([{'kind': 'text', 'text': grouped['content'], **text_structure(grouped)}])
    chunks = prepare_document_chunks('', body, chunk_size=420, chunk_overlap=0, paragraph_min_chars=0)
    assert [chunk[1] for chunk in chunks] == [first, second]




@pytest.mark.parametrize('filename', ['안내.hwp', '안내.hwpx', '안내.pdf', '안내.docx', '안내.doc', '안내.pptx', '안내.xlsx'])
@pytest.mark.parametrize('provenance', [False, True])
def test_all_attachment_formats_preserve_complete_nested_table_and_original_offsets(filename, provenance):
    table = '<table><tr><td>외부 셀<br>' + TABLE + '</td></tr></table>'
    text = '앞 본문\n\n' + table + '\n\n' + '뒤 본문 ' * 120
    document = build_document(text, filename=filename)
    chunks = prepare_document_chunks('공지', '', [{'name': filename, 'text': text, 'document': document}],
                                     chunk_size=100, chunk_overlap=20, include_provenance=provenance)
    table_chunks = [c for c in chunks if '<table>' in c[1]]
    assert len(table_chunks) == 1
    assert table in table_chunks[0][1]
    assert all('</table>' not in c[1] for c in chunks if c not in table_chunks)
    assert chunks[0][1].index('앞 본문') >= 0
    assert '뒤 본문' in chunks[-1][1]
    if provenance:
        for _, content, _, _, source in chunks:
            raw = content[source['content_offset']:]
            for span in source['spans']:
                assert raw[span['start']:span['end']] == text[span['source_start']:span['source_end']]


def test_inline_image_ocr_and_description_are_intact_and_followed_by_prose():
    image = '[본문 그림 1]\n[그림 원문] ' + '마감일 안내\n' * 50 + '[그림 설명] ' + '사진 설명 ' * 70
    text = '앞 본문\n\n' + image + '\n\n뒤 본문\n\n[본문 그림 2]\n[그림 설명] 두 번째 사진'
    chunks = prepare_document_chunks('공지', text, include_provenance=True, chunk_size=100, chunk_overlap=20)
    pictures = [c for c in chunks if '[본문 그림 1]' in c[1]]
    assert len(pictures) == 1 and image in pictures[0][1]
    assert '뒤 본문' not in pictures[0][1]
    assert any('[본문 그림 2]' in c[1] for c in chunks)
    assert not any('[그림 원문]' in c[1] or '마감일 안내' in c[1] for c in chunks if c not in pictures)


@pytest.mark.parametrize('provenance', [False, True])
def test_independent_image_without_marker_preserves_paragraphs(provenance):
    image = ('OCR 원문 ' * 50 + '\n\n' + '설명 ' * 100).strip()
    chunks = prepare_document_chunks('', '', [{'name': '사진.png', 'text': image, 'type': 'attachment_figure'}],
                                     chunk_size=80, chunk_overlap=20, include_provenance=provenance)
    assert len(chunks) == 1 and chunks[0][1] == image


def test_excel_sheet_keeps_headers_and_every_row_together():
    sheet = '[Sheet: 접수 현황]\n[표 헤더] 대상 | 접수인원\n' + '\n'.join(f'[행] 학과{i} | {i}명' for i in range(80)) + '\n[End Sheet: 접수 현황]'
    text = sheet + '\n\n[Sheet: 환불]\n[표 헤더] 대상 | 환불액\n[행] 졸업자 | 100원\n[End Sheet: 환불]'
    chunks = chunk_text(text, chunk_size=100, overlap=20)
    assert sheet in chunks[0]
    assert '[Sheet: 환불]' not in chunks[0]
    assert all('학과' not in c for c in chunks[1:])


def test_overlap_before_short_complete_sheets_does_not_duplicate_them():
    first = '[Sheet: Sheet1]\n<table><tr><td>' + '값' * 140 + '</td></tr></table>\n[End Sheet: Sheet1]'
    second = '[Sheet: Sheet2]\n\n[End Sheet: Sheet2]'
    third = '[Sheet: Sheet3]\n\n[End Sheet: Sheet3]'
    text = first + '\n\n' + second + '\n\n' + third + '\n\n' + '뒤 본문 ' * 70
    protected = atomic_ranges(text)
    ranges = list(chunk_ranges(text, 280, 80, protected=protected))
    for start,end in protected:
        assert sum(a <= start and b >= end for a,b in ranges) == 1
        assert all(not (start < boundary < end) for pair in ranges for boundary in pair)
    assert set(i for a,b in ranges for i in range(a,b)) == set(range(len(text)))


def test_one_pdf_table_can_span_pages_without_losing_provenance():
    text = '[PDF 1페이지]\n앞 본문\n\n<table><tr><td>1페이지 셀</td></tr>\n[PDF 2페이지]\n<tr><td>2페이지 셀</td></tr></table>\n\n뒤 본문'
    document = build_document(text, filename='안내.pdf')
    chunks = prepare_document_chunks('', '', [{'name': '안내.pdf', 'document': document}],
                                     chunk_size=50, chunk_overlap=10, include_provenance=True)
    tables = [c for c in chunks if '<table>' in c[1]]
    assert len(tables) == 1 and '</table>' in tables[0][1]
    assert tables[0][4]['page_start'] == 1 and tables[0][4]['page_end'] == 2
    assert {s['page_start'] for s in tables[0][4]['spans']} == {1, 2}
    assert not any('2페이지 셀' in c[1] for c in chunks if c not in tables)


def test_overlap_never_repeats_a_partial_object_or_stalls_after_short_intro():
    text = '안내\n' + TABLE + '\n' + '뒤 본문 ' * 100
    ranges = list(chunk_ranges(text, 100, 80, protected=atomic_ranges(text)))
    assert len(ranges) < 40
    assert all(ranges[i][1] < ranges[i+1][1] for i in range(len(ranges)-1))
    for a, b in atomic_ranges(text):
        assert all(not (a < boundary < b) for pair in ranges for boundary in pair)
    covered = set(i for a, b in ranges for i in range(a, b))
    assert covered == set(range(len(text)))


def test_html_comment_does_not_create_a_table_and_unclosed_table_is_preserved():
    text = '<!-- <table> -->\n' + '본문 ' * 100
    assert atomic_ranges(text) == []
    assert len(chunk_text(text, 100, 20)) > 1
    broken = '<table><tr><td>' + '추출 원문 ' * 100
    assert chunk_text(broken, 100, 20) == [broken.strip()]


def test_native_ollama_rejects_oversized_atomic_input_without_retrying_fragments(monkeypatch):
    requests = []
    def post(url, **kwargs):
        requests.append((url, kwargs))
        return httpx.Response(400, json={'error': 'input length exceeds maximum context length'}, request=httpx.Request('POST', url))
    monkeypatch.setattr('embedding.ollama.httpx.post', post)
    client = OllamaEmbeddings('bge-m3', 'http://local.test/proxy/v1', '', 3)
    with pytest.raises(ValueError, match='입력 한도'):
        client.embed_documents([TABLE])
    assert len(requests) == 1
    assert requests[0][0] == 'http://local.test/proxy/api/embed'
    assert requests[0][1]['json'] == {'model': 'bge-m3', 'input': [TABLE], 'truncate': False}


def test_native_ollama_response_count_and_query_dimension(monkeypatch):
    def post(url, **kwargs):
        return httpx.Response(200, json={'embeddings': [[0.1, 0.2, 0.3]]}, request=httpx.Request('POST', url))
    monkeypatch.setattr('embedding.ollama.httpx.post', post)
    client = OllamaEmbeddings('bge-m3', '', '', 3)
    assert client.embed_query('질문') == [0.1, 0.2, 0.3]
    with pytest.raises(RuntimeError, match='개수'):
        client.embed_documents(['표1', '표2'])






def test_multiline_body_image_has_explicit_end_before_following_prose():
    image = '[본문 그림 1]\n[그림 원문] ' + 'OCR 문단\n\n' * 20 + '[그림 설명] 설명\n\n설명 다음 문단\n[본문 그림 1 끝]'
    body = '앞 본문\n\n' + image + '\n\n뒤 본문'
    chunks = prepare_document_chunks('', body, chunk_size=100, chunk_overlap=20, include_provenance=True)
    pictures = [c for c in chunks if '[본문 그림 1]' in c[1]]
    assert len(pictures) == 1 and image in pictures[0][1]
    assert '뒤 본문' not in pictures[0][1]
    assert chunks[-1][1].strip() == '뒤 본문'
    spans = pictures[0][4]['spans']
    assert all(span['source_start'] < span['source_end'] for span in spans)
    assert all(span['source_end'] <= body.index('뒤 본문') for span in spans)


def test_legacy_xls_sheets_and_ppt_table_rows_keep_their_boundaries():
    sheet = '[Sheet: 첫 시트]\n' + '[행 1] A1=대상 | B1=금액 |\n' * 30
    text = sheet + '\n[Sheet: 다음 시트]\n[행 1] A1=환불 | B1=100 |'
    chunks = chunk_text(text, 100, 20)
    assert sheet.rstrip() in chunks[0]
    assert '[Sheet: 다음 시트]' not in chunks[0]
    rows = ''.join(f'[표 행 {i}] 대상{i} | {i}명 |\n' for i in range(40))
    chunks = chunk_text('[슬라이드 1]\n' + rows + '\n뒤 본문', 100, 20)
    tables = [c for c in chunks if '[표 행 0]' in c]
    assert len(tables) == 1 and rows.rstrip() in tables[0]


def test_xlsx_reader_preserves_each_sheet_as_a_complete_table(tmp_path):
    from openpyxl import Workbook
    from extractors.office import read_office
    workbook = Workbook()
    sheet = workbook.active
    sheet.title = '접수'
    sheet.append(['대상', '접수인원'])
    for i in range(50):
        sheet.append([f'학과{i}', i])
    refund = workbook.create_sheet('환불')
    refund.append(['대상', '환불액'])
    refund.append(['졸업자', 100])
    original = io.BytesIO()
    workbook.save(original)
    document = read_office(original.getvalue(), '안내.xlsx', tmp_path)['document']
    chunks = prepare_document_chunks('', '', [{'name': '안내.xlsx', 'document': document}],
                                     chunk_size=100, chunk_overlap=20, include_provenance=True)
    tables = [c for c in chunks if c[4]['sheet_name'] == '접수'
              and any(span['kind'] == 'table' for span in c[4]['spans'])]
    assert len(tables) == 1 and '학과49' in tables[0][1] and '졸업자' not in tables[0][1]
    assert any(c[4]['sheet_name'] == '환불' and '졸업자' in c[1] for c in chunks)


def test_markdown_table_without_outer_pipes_keeps_every_row():
    table = '대상 | 인원\n--- | ---\n' + '\n'.join(f'학과{i} | {i}' for i in range(40))
    chunks = chunk_text('앞 본문\n\n' + table + '\n\n뒤 본문', 80, 20)
    tables = [c for c in chunks if '대상 | 인원' in c]
    assert len(tables) == 1 and table in tables[0]
    assert not any('학과' in c for c in chunks if c not in tables)


def test_ollama_physical_batch_rejection_isolates_one_row_without_changing_parent(monkeypatch):
    from embedding.search_inputs import embed_prepared
    requests = []
    def post(url, **kwargs):
        texts = kwargs['json']['input']
        requests.append(texts)
        assert kwargs['json']['truncate'] is False
        too_large = any(len(text.encode('utf-8')) > 700 for text in texts)
        return httpx.Response(413 if too_large else 200,
            json={'error':'input (3845 tokens) is too large to process. increase the physical batch size (current batch size: 2048)'} if too_large else {'embeddings':[[1.,0.] for _ in texts]},
            request=httpx.Request('POST',url))
    monkeypatch.setattr('embedding.ollama.httpx.post',post)
    original='<table><tr><th>과목</th><th>학점</th></tr>'+''.join(f'<tr><td>교과목{i}</td><td>3</td></tr>' for i in range(40))+'<tr><td>'+('긴 행 원문'*300)+'</td><td>3</td></tr></table>'
    result=embed_prepared([(0,original,'attachment','교과.xlsx',{})],OllamaEmbeddings('bge-m3','','',2),dimension=2)
    assert result[0][1] == original
    segments=result[0][5]['_search_segments']
    assert len(requests)>1 and len(segments)>1
    assert sum(bool(part.get('error')) for part in segments)==1
    failed=next(part for part in segments if part.get('error'))
    assert '긴 행 원문'*300 in failed['embedding_text']
    assert failed['source']['row_start']==failed['source']['row_end']==42
    assert all(part.get('embedding') for part in segments if not part.get('error'))
    assert all(any(f'교과목{i}' in part['embedding_text'] for part in segments) for i in range(40))


def test_unrelated_413_is_not_misclassified_as_model_input_limit(monkeypatch):
    def post(url,**kwargs):
        return httpx.Response(413,json={'error':'gateway payload too large'},request=httpx.Request('POST',url))
    monkeypatch.setattr('embedding.ollama.httpx.post',post)
    with pytest.raises(httpx.HTTPStatusError):
        OllamaEmbeddings('bge-m3','','',2).embed_documents(['text'])
