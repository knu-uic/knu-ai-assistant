import pytest
from embedding.search_inputs import projections, embed_prepared, read_rows


def table(rows):
    return '<table><thead><tr><th>과목명</th><th>학점</th></tr></thead>' + ''.join(f'<tr><td>자료구조{i}</td><td>3</td></tr>' for i in range(rows)) + '</table>'


def test_header_value_projection_does_not_rewrite_source():
    source = '[문서] 교과과정\n' + table(15)
    parts = projections(source, '교과.pdf')
    assert len(parts) > 1
    assert all('학점: 3' in p['embedding_text'] for p in parts)
    assert all('<td>' not in p['embedding_text'] for p in parts)
    covered = [i for p in parts for i in range(p['source']['row_start'], p['source']['row_end']+1)]
    assert covered == list(range(2,17))
    window = read_rows(source, parts[-1]['source']['table_id'], 15,16)
    assert '과목명' in window['content'] and '자료구조14' in window['content']
    assert read_rows(source, parts[0]['source']['table_id'], 1,16)['content'] == source
    with pytest.raises(ValueError): read_rows(source, parts[0]['source']['table_id'], 1,17)


def test_merged_headers_and_no_invented_labels():
    source = '<table><thead><tr><th rowspan="2">년도</th><th colspan="2">판매</th></tr><tr><th>A사</th><th>B사</th></tr></thead><tr><td>2022</td><td>4.3</td><td>2.4</td></tr></table>'
    p = projections(source)[0]
    assert '년도: 2022' in p['embedding_text']
    assert '판매 / A사: 4.3' in p['embedding_text']
    assert p['source']['header_basis'] == 'explicit_header'
    raw = projections('<table><tr><td>2022</td><td>4</td></tr><tr><td>2023</td><td>5</td></tr></table>')[0]
    assert raw['source']['header_basis'] == 'unresolved'
    assert '년도' not in raw['embedding_text']


def test_nested_tables_have_separate_search_views_and_keep_original_parent():
    original = '<table><tr><td><table><tr><td>세부 내용</td></tr></table></td></tr></table>'
    parts = projections(original)
    p = parts[0]
    assert len(parts) == 1 and '세부 내용' in p['embedding_text']
    assert p['source']['row_lookup_supported']
    assert p['source']['table_id'] == p['source']['parent_table_id'] + '.1'
    assert '세부 내용' in read_rows(original,p['source']['table_id'],1,1)['content']
    with pytest.raises(ValueError): read_rows(original,p['source']['parent_table_id'],1,1)


def test_context_limit_splits_complete_rows_and_keeps_other_sources():
    class Embedder:
        def embed_documents(self, texts):
            if any(len(t) > 280 for t in texts): raise ValueError('context length exceeded')
            return [[1.,0.] for _ in texts]
    original = table(80)
    indexed = embed_prepared([(0,original,'attachment','과목.pdf',{}),
        (1,'불가능'*1000,'body',None,{}),(2,'정상 본문','body',None,{})],Embedder(),dimension=2)
    assert indexed[0][1] == original
    segments = indexed[0][5]['_search_segments']
    assert all(s['embedding'] for s in segments)
    covered = [i for s in segments for i in range(s['source']['row_start'],s['source']['row_end']+1)]
    assert covered == list(range(2,82))
    assert indexed[1][2] is None and indexed[1][5]['embedding_status'] == 'partial'
    assert indexed[2][2] == [1.,0.]


def test_dimension_mismatch_not_hidden():
    class Embedder:
        def embed_documents(self,texts): return [[1.] for t in texts]
    with pytest.raises(RuntimeError): embed_prepared([(0,'text','body',None,{})],Embedder(),dimension=2)


def test_native_provenance_not_embedded():
    original = '[공지]\n{"text":"자료구조", "source":{"path":"metadata"},"borderFillId":12}'
    p = projections(original)[0]
    assert p['content'] == original
    assert '자료구조' in p['embedding_text'] and 'borderFillId' not in p['embedding_text']


def test_markdown_search_view_preserves_source_and_header():
    original = '교과과정\n| 과목명 | 학점 |\n| --- | --- |\n' + ''.join(f'| 자료구조{i} | 3 |\n' for i in range(25))
    parts = projections(original)
    assert len(parts)>1
    assert '과목명: 자료구조24' in parts[-1]['embedding_text']
    assert parts[-1]['source']['header_basis']=='explicit_header'
    assert read_rows(original,parts[0]['source']['table_id'],1,26)['content']==original


def test_each_table_keeps_its_actual_preceding_caption():
    source = '표 A\n' + table(1) + '\n표 B\n' + table(1)
    parts=projections(source)
    assert '표 B' in parts[1]['embedding_text'] and '표 A' not in parts[1]['embedding_text']


def test_first_data_row_is_not_header_context_and_equal_cells_keep_positions():
    original = '<table><tr><td>구분</td><td>2020년</td><td>2021년</td></tr><tr><td>택견</td><td>225</td><td>225</td></tr><tr><td>검도</td><td>230</td><td>240</td></tr></table>'
    p = projections(original)[0]
    assert p['source']['context_rows'] == [1]
    assert '구분: 택견; 2020년: 225; 2021년: 225' in p['embedding_text']
    raw = projections('<table><tr><td>1</td><td>1</td><td>2</td></tr></table>')[0]
    assert '1 | 1 | 2' in raw['embedding_text']


def test_merged_data_inherits_header_in_every_split_row():
    original = '<table><tr><td>일자</td><td>기업명</td><td>학과</td></tr><tr><td rowspan="3">10.28.(수)</td><td>기업A</td><td>경영학과</td></tr><tr><td>기업B</td><td>기계학과</td></tr><tr><td>기업C</td><td>간호학과</td></tr></table>'
    parts = projections(original)
    assert len(parts)>1
    for company in ['기업A','기업B','기업C']:
        assert any('일자: 10.28.(수); 기업명: '+company in p['embedding_text'] for p in parts)
    assert read_rows(original,parts[0]['source']['table_id'],3,3)['content'].count('10.28.(수)') == 1


def test_ambiguous_merged_header_is_not_invented_and_title_is_separate():
    ambiguous = '<table><tr><td rowspan="2">학생정보</td><td>성명</td><td></td></tr><tr><td>학과</td><td></td></tr></table>'
    p = projections(ambiguous)[0]
    assert p['source']['header_basis'] == 'unresolved'
    assert '학생정보:' not in p['embedding_text'] and '성명:' not in p['embedding_text']
    titled = '<table><tr><td colspan="2">교과목</td></tr><tr><td>과목명</td><td>학점</td></tr><tr><td>자료구조</td><td>3</td></tr></table>'
    p = projections(titled)[0]
    assert p['source']['context_rows'] == [1,2]
    assert '과목명: 자료구조; 학점: 3' in p['embedding_text']


def test_row_header_th_is_not_a_column_header():
    original = '<table><tr><th scope="row">택견</th><td>225</td></tr><tr><th scope="row">검도</th><td>230</td></tr></table>'
    p = projections(original)[0]
    assert p['source']['header_basis'] == 'unresolved'
    assert '택견: 검도' not in p['embedding_text']


def test_nested_child_ids_do_not_renumber_existing_top_level_tables():
    original = '<table><tr><td><table><tr><td>내부</td></tr></table></td></tr></table>' + table(1)
    parts = projections(original)
    assert parts[0]['source']['table_id'] == parts[0]['source']['parent_table_id'] + '.1'
    assert parts[1]['source']['table_id'].endswith('-2')
    assert '자료구조0' in read_rows(original,parts[1]['source']['table_id'],2,2)['content']


def test_nested_large_table_splits_at_rows_and_retains_parent_identity_on_retry():
    original = '<table><tr><td>멘토 목록</td><td>'+table(60)+'</td></tr></table>'
    class Limited:
        def embed_documents(self,texts):
            if any(len(t)>220 for t in texts): raise ValueError('context length exceeded')
            return [[1.,0.] for _ in texts]
    result = embed_prepared([(0,original,'attachment','신청서.hwp',{})],Limited(),dimension=2)
    assert result[0][1] == original
    segments = result[0][5]['_search_segments']
    children = [s for s in segments if s['source'].get('parent_table_id')]
    assert len(children)>1 and all(s.get('embedding') for s in segments)
    assert all(s['source']['row_lookup_supported'] for s in children)
    covered = [i for s in children for i in range(s['source']['row_start'],s['source']['row_end']+1)]
    assert covered == list(range(2,62))
    assert any('과목명: 자료구조0' in s['embedding_text'] for s in children)


def test_horizontal_merge_repeats_once_but_distinct_equal_cells_are_retained():
    original = '<table><tr><td colspan="2">참여여부</td><td colspan="3">□ 10월 28일(수), □ 10월 29일(목) 19:00~21:00</td></tr><tr><td>같음</td><td>같음</td><td>10</td><td>10</td><td></td></tr></table>'
    part = projections(original)[0]
    assert part['source']['row_start'] == part['source']['row_end'] == 1
    assert part['embedding_text'].count('참여여부') == 1
    assert part['embedding_text'].count('19:00~21:00') == 1
    assert '같음 | 같음 | 10 | 10 | ' in projections(original)[1]['embedding_text']
    row = read_rows(original,part['source']['table_id'],1,1)
    assert 'colspan="2"' in row['content'] and 'colspan="3"' in row['content']


def test_merged_value_keeps_all_affected_headers_without_claiming_independent_values():
    original = '<table><tr><th>이름</th><th>2020년</th><th>2021년</th></tr><tr><td>A</td><td colspan="2">10</td></tr><tr><td>B</td><td>10</td><td>10</td></tr></table>'
    text = projections(original)[0]['embedding_text']
    assert '이름: A; 2020년 / 2021년 [병합 셀]: 10' in text
    assert '이름: B; 2020년: 10; 2021년: 10' in projections(original)[1]['embedding_text']
    assert '이름: B' not in text


def test_vertical_merge_still_repeats_per_search_row_and_row_window_preserves_span():
    original = '<table><tr><th>일자</th><th>기업</th></tr><tr><td rowspan="3">10월 28일</td><td>A</td></tr><tr><td>B</td></tr><tr><td>C</td></tr></table>'
    part = projections(original)[0]
    assert len(projections(original)) == 3
    assert all(p['embedding_text'].count('일자: 10월 28일') == 1 for p in projections(original))
    window = read_rows(original,part['source']['table_id'],3,4)
    assert 'rowspan="2"' in window['content']
    assert window['content'].count('10월 28일') == 1
    from bs4 import BeautifulSoup
    from embedding.search_inputs import _grid
    grid = _grid(BeautifulSoup(window['content'],'html.parser').find('table'))
    assert grid[1:] == [['10월 28일','B'],['10월 28일','C']]


def test_context_never_deduplicates_independent_source_cells_with_equal_text():
    original = '<table><tr><td>同名</td><td>同名</td><td><table><tr><td>子表</td></tr></table></td></tr></table>'
    child = next(p for p in projections(original) if p['source']['parent_table_id'])
    assert '同名 | 同名' in child['embedding_text']


def test_one_data_row_per_vector_has_caption_headers_and_no_neighbor_overlap():
    original='<table><caption>学科別 지급액 · 단위: 원</caption><thead><tr><th>학과</th><th>금액</th></tr></thead><tr><td>컴퓨터공학과</td><td>1000000</td></tr><tr><td>경영학과</td><td>800000</td></tr><tr><td></td><td> </td></tr></table>'
    parts=projections(original,'장학금.xlsx')
    assert len(parts)==2
    for i,part in enumerate(parts,2):
        assert part['source']['row_start']==part['source']['row_end']==i
        assert part['source']['table_row_count']==4
        assert part['source']['search_unit']=='table_row'
        assert '学科別 지급액 · 단위: 원' in part['embedding_text']
        assert '장학금.xlsx' in part['embedding_text']
    assert '학과: 컴퓨터공학과; 금액: 1000000' in parts[0]['embedding_text']
    assert '경영학과' not in parts[0]['embedding_text']
    assert '컴퓨터공학과' not in parts[1]['embedding_text']
    assert read_rows(original,parts[0]['source']['table_id'],1,4)['content']==original


def test_long_row_is_not_split_at_former_byte_budget_and_other_rows_still_embed():
    long='긴 셀 원문'*1500
    original='<table><tr><th>이름</th><th>내용</th></tr><tr><td>A</td><td>'+long+'</td></tr><tr><td>B</td><td>짧은 내용</td></tr></table>'
    class Limited:
        def embed_documents(self,texts):
            if any(len(t)>500 for t in texts):raise ValueError('context length exceeded')
            return [[1.,0.] for t in texts]
    result=embed_prepared([(0,original,'attachment','자료.docx',{})],Limited(),dimension=2)[0]
    assert result[1]==original
    parts=result[5]['_search_segments']
    assert len(parts)==2 and long in parts[0]['embedding_text']
    assert parts[0].get('error') and parts[0]['source']['row_start']==parts[0]['source']['row_end']==2
    assert parts[1]['embedding']==[1.,0.]


def test_heading_only_table_keeps_source_context_without_invented_data():
    parts=projections('<table><tr><th>과목</th><th>학점</th></tr></table>')
    assert len(parts)==1 and parts[0]['source']['search_unit']=='table_context'
    assert parts[0]['embedding_text'].strip()=='과목 | 학점'


def test_many_row_vectors_share_bounded_requests_without_merging_rows():
    calls=[]
    class Embedder:
        def embed_documents(self,texts):
            calls.append(texts)
            return [[1.,0.] for _ in texts]
    source=table(130)
    result=embed_prepared([(0,source,'attachment','목록.xlsx',{})],Embedder(),dimension=2)[0]
    assert [len(c) for c in calls]==[64,64,2]
    parts=result[5]['_search_segments']
    assert len(parts)==130
    assert all(p['source']['row_start']==p['source']['row_end'] for p in parts)
    assert [p['source']['row_start'] for p in parts]==list(range(2,132))
    assert result[1]==source
