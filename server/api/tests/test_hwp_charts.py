import json
from pathlib import Path

from extractors.hwp_charts import chart_original_text, parse_chart_xml, prepare_chart_contexts, resolve_charts
from extractors.rhwp_reader import walk_blocks
from extractors.source_document import source_units
import extractors.hwp_structured as hwp


XML = '''<c:chartSpace xmlns:c="http://schemas.openxmlformats.org/drawingml/2006/chart"
xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"><c:chart>
<c:title><c:tx><c:rich><a:p><a:r><a:t>신청 인원</a:t></a:r></a:p></c:rich></c:tx></c:title>
<c:plotArea><c:lineChart><c:ser><c:tx><c:v>학생</c:v></c:tx>
<c:cat><c:strLit><c:pt idx="0"><c:v>2023</c:v></c:pt><c:pt idx="2"><c:v>2025</c:v></c:pt></c:strLit></c:cat>
<c:val><c:numLit><c:ptCount val="3"/><c:pt idx="0"><c:v>10</c:v></c:pt>
<c:pt idx="2"><c:v>30</c:v></c:pt></c:numLit></c:val>
</c:ser></c:lineChart></c:plotArea></c:chart></c:chartSpace>'''


def test_sparse_chart_points_keep_indices_and_never_invent_missing_zeroes():
    chart = parse_chart_xml(XML)
    assert chart["title"] == "신청 인원" and chart["dataStatus"] == "partial"
    assert chart["series"][0]["points"] == [
        {"index": "0", "category": "2023", "value": "10"},
        {"index": "2", "category": "2025", "value": "30"}]
    invalid = parse_chart_xml(XML.replace(">30<", ">not-a-number<"))
    assert invalid["series"][0]["points"][1]["value"] == "미확인"
    assert parse_chart_xml('<!DOCTYPE a [<!ENTITY x "fake">]><a>&x;</a>')["dataStatus"] == "unavailable"


def test_chart_parts_preserve_inline_cell_order_and_source_provenance(tmp_path, monkeypatch):
    source = {"section_index": 1, "paragraph_index": 2, "path": [{"kind": "cell", "row": 0, "column": 0}],
              "page_start": 3, "page_end": 3}
    native = {"blocks": [{"type": "table", "rows": 1, "columns": 1, "source": source, "cells": [
        {"row": 0, "column": 0, "rowSpan": 1, "columnSpan": 1, "blocks": [
            {"type": "paragraph", "text": "앞 문단", "source": source},
            {"type": "embedded_object", "binaryId": 60001, "source": source},
            {"type": "paragraph", "text": "뒤 문단", "source": source}]}]}],
        "binaries": [{"binaryId": 60001, "chart": {"sourceFormat": "ooxml", "xml": XML}}]}
    resolve_charts(native, walk_blocks)
    monkeypatch.setattr(hwp, "read_document", lambda *_: native)
    # Native chart XML is preserved as an asset, not handed to the image analyzer.
    binary = tmp_path / "BINea61.ooxmlchart"
    binary.write_text(XML)
    native["binaries"][0].update(filename=binary.name, storage_path=str(binary))
    result = hwp.extract_hwp_structured(b"source", "test.hwpx", assets_root=tmp_path / "assets")
    text = result["markdown"]
    assert text.index("앞 문단") < text.index("&lt;차트 원문:") < text.index("뒤 문단")
    assert "| 2023 | 10 |" in text and "| 2025 | 30 |" in text and "원문 추출 미완료" in text
    assert result["quality"]["chartCount"] == 1 and result["quality"]["chartReviewCount"] == 1
    spans = result["document"]["blocks"]
    assert "".join(s["text"] for s in spans) == text
    assert all(s["origin"] == "extracted" for s in spans)
    assert next(s for s in spans if s["kind"] == "chart_original")["origin"] == "extracted"
    _, metadata = next(source_units(result["document"]))
    assert metadata["page_start"] == 3
    assert all(s["source_location"] == source for s in metadata["spans"])


def test_unknown_ole_is_not_mislabelled_as_a_chart_and_missing_chart_is_visible(tmp_path, monkeypatch):
    blocks = [{"type": "chart", "chartType": "unknown", "dataStatus": "unavailable"},
              {"type": "embedded_object", "binaryId": 5}]
    native = {"blocks": blocks, "binaries": []}
    resolve_charts(native, walk_blocks)
    monkeypatch.setattr(hwp, "read_document", lambda *_: native)
    result = hwp.extract_hwp_structured(b"source", "test.hwp", assets_root=tmp_path)
    assert "<차트 원문:" in result["markdown"] and "<삽입개체:" in result["markdown"]
    assert result["review_required"]
    structure = json.loads(Path(result["structure_path"]).read_text())
    assert structure["blocks"][1]["type"] == "embedded_object"


def test_legacy_grid_keeps_cell_roles_values_and_offsets_without_axis_inference(tmp_path, monkeypatch):
    source = {"section_index": 0, "paragraph_index": 2, "path": [{"kind": "control", "index": 0}],
              "page_start": 1, "page_end": 1}
    data = {"dataTable": {"rowLabels": ["행1", "행2"], "columnLabels": ["열1", "열2"], "cells": [
        [{"value": "-5", "valueType": "VtInteger", "valueByteRange": [30, 34]},
         {"value": "0", "valueType": "VtInteger", "valueByteRange": [50, 54]}],
        [{"value": "1.25", "valueType": "VtDouble", "valueByteRange": [70, 78]},
         {"value": None, "valueType": "empty"}]]},
        "dataProvenance": {"stream": "Contents", "layout": "vtchart6_datagrid1_matrix1", "rowCount": 2, "columnCount": 2},
        "metadataStatus": "unavailable"}
    native = {"blocks": [{"type": "paragraph", "text": "앞", "source": source},
                         {"type": "embedded_object", "binaryId": 1, "source": source},
                         {"type": "paragraph", "text": "뒤", "source": source}],
              "binaries": [{"binaryId": 1, "chart": {"sourceFormat": "legacy_ole", "dataStatus": "parsed", "data": data}}]}
    resolve_charts(native, walk_blocks)
    chart = native["blocks"][1]
    text = chart_original_text(chart)
    assert text.endswith("행1: 열1=-5; 열2=0\n행2: 열1=1.25; 열2=빈 셀")
    assert "제목: 미확인" in text and "의미 정보 추출 미완료" in text
    assert "series" not in chart and "xAxis" not in chart and "title" not in chart
    assert chart["dataTable"]["cells"][0][0]["valueByteRange"] == [30, 34]
    binary = tmp_path / "BIN0001.ole"
    binary.write_bytes(b"original embedded chart")
    native["binaries"][0].update(filename=binary.name, storage_path=str(binary))
    monkeypatch.setattr(hwp, "read_document", lambda *_: native)
    result = hwp.extract_hwp_structured(b"source", "test.hwp", assets_root=tmp_path)
    assert result["markdown"].index("앞") < result["markdown"].index("<차트 원문:") < result["markdown"].index("뒤")
    assert result["quality"]["chartReviewCount"] == 1
    assert result["quality"]["chartDataReviewCount"] == 0
    assert result["quality"]["chartMetadataReviewCount"] == 1
    assert result["review_reasons"] == ["chart_metadata_requires_review", "chart_context_requires_review"]
    assert result["review_required"]
    assert all(s["origin"] == "extracted" for s in result["document"]["blocks"])


def test_unsupported_legacy_chart_keeps_failure_reason():
    native = {"blocks": [{"type": "embedded_object", "binaryId": 1}],
              "binaries": [{"binaryId": 1, "chart": {"sourceFormat": "legacy_ole", "dataStatus": "unavailable",
                  "reviewReason": "legacy_chart_layout_unsupported"}}]}
    resolve_charts(native, walk_blocks)
    assert native["blocks"][0]["dataReviewReason"] == "legacy_chart_layout_unsupported"
    assert "추출 미완료" in native["blocks"][0]["originalText"]


def semantic_xml():
    return XML.replace('c:ptCount val="3"', 'c:ptCount val="2"').replace(
        '</c:ser></c:lineChart>', '</c:ser><c:axId val="11"/><c:axId val="22"/></c:lineChart>').replace(
        '</c:plotArea>', '''<c:catAx><c:axId val="11"/><c:axPos val="b"/><c:title><c:tx>
        <c:strRef><c:strCache><c:pt idx="0"><c:v>연도</c:v></c:pt></c:strCache></c:strRef>
        </c:tx></c:title></c:catAx><c:valAx><c:axId val="22"/><c:axPos val="l"/>
        <c:title><c:tx><c:rich><a:p><a:r><a:t>신청 인원(명)</a:t></a:r></a:p></c:rich></c:tx></c:title>
        <c:numFmt formatCode='0"명"'/><c:dispUnits><c:builtInUnit val="hundreds"/></c:dispUnits>
        </c:valAx></c:plotArea>''').replace(
        '</c:chart>', '<c:legend><c:legendPos val="r"/></c:legend></c:chart>')


def test_original_title_axes_units_and_legend_are_read_without_rescaling_values():
    chart = parse_chart_xml(semantic_xml())
    assert chart["metadataStatus"] == "parsed" and chart["dataStatus"] == "parsed"
    assert chart["axes"][0]["id"] == "11" and chart["axes"][0]["label"] == "연도"
    assert chart["axes"][1]["label"] == "신청 인원(명)"
    assert chart["axes"][1]["numberFormat"] == '0"명"'
    assert chart["axes"][1]["displayUnits"]["builtIn"] == "hundreds"
    assert chart["legend"] == {"present": True, "position": "r", "hiddenIndices": []}
    assert chart["series"][0]["axisIds"] == ["11", "22"]
    text = chart_original_text(chart)
    assert all(value in text for value in ['제목: 신청 인원', '연도', '신청 인원(명)', '0"명"', 'builtIn=hundreds', '학생 신청 인원(명)', '| 2023 | 10 |', '| 2025 | 30 |'])
    assert "2023=1000" not in text


def test_missing_cached_title_is_unavailable_instead_of_mistaken_for_absence():
    xml = semantic_xml().replace('<c:rich><a:p><a:r><a:t>신청 인원</a:t></a:r></a:p></c:rich>',
                                 '<c:strRef><c:f>Sheet1!$A$1</c:f><c:strCache><c:ptCount val="0"/></c:strCache></c:strRef>')
    chart = parse_chart_xml(xml)
    assert chart["dataStatus"] == "parsed" and chart["metadataStatus"] == "partial"
    assert chart["metadataFields"]["title"] == "unavailable"
    assert "제목: 미확인" in chart_original_text(chart)
    assert "의미 정보 추출 미완료" in chart_original_text(chart)


def test_scatter_coordinates_match_by_index_and_missing_y_is_never_invented():
    xml = '''<c:chartSpace xmlns:c="http://schemas.openxmlformats.org/drawingml/2006/chart"><c:chart>
    <c:plotArea><c:scatterChart><c:ser><c:tx><c:v>측정</c:v></c:tx>
    <c:xVal><c:numLit><c:ptCount val="3"/><c:pt idx="0"><c:v>0</c:v></c:pt>
    <c:pt idx="1"><c:v>-2.5</c:v></c:pt><c:pt idx="2"><c:v>7</c:v></c:pt></c:numLit></c:xVal>
    <c:yVal><c:numLit><c:ptCount val="2"/><c:pt idx="1"><c:v>9</c:v></c:pt>
    <c:pt idx="0"><c:v>4</c:v></c:pt></c:numLit></c:yVal></c:ser></c:scatterChart>
    </c:plotArea></c:chart></c:chartSpace>'''
    chart = parse_chart_xml(xml)
    assert chart["dataStatus"] == "partial"
    assert [(p["index"], p["x"], p["value"]) for p in chart["series"][0]["points"]] == [
        ("1", "-2.5", "9"), ("0", "0", "4"), ("2", "7", "미확인")]
    assert "| -2.5 | 9 |" in chart_original_text(chart)
    assert "| 7 | 미기재 |" in chart_original_text(chart)


def test_complete_chart_keeps_metadata_nearby_source_and_exact_offsets(tmp_path, monkeypatch):
    from embedding.embed import prepare_document_chunks
    source = {"section_index": 0, "paragraph_index": 3, "path": [{"kind": "control", "index": 0}],
              "page_start": 2, "page_end": 2}
    from xml.etree import ElementTree as ET
    from extractors.hwp_charts import NS
    root = ET.fromstring(semantic_xml())
    for path, prefix in [(".//c:cat/c:strLit", "연도"), (".//c:val/c:numLit", "")]:
        container = root.find(path, NS)
        container.clear()
        ET.SubElement(container, "{"+NS["c"]+"}ptCount", val="40")
        for i in range(40):
            point = ET.SubElement(container, "{"+NS["c"]+"}pt", idx=str(i))
            ET.SubElement(point, "{"+NS["c"]+"}v").text = prefix+str(i)
    chart = {"type": "chart", "source": source, **parse_chart_xml(ET.tostring(root, encoding="unicode"))}
    caption_source = {**source, "path": source["path"] + [{"kind": "caption"}, {"kind": "paragraph", "index": 0}]}
    blocks = [{"type": "paragraph", "text": "신청 집계이며 중복 신청은 제외한다.", "source": source}, chart,
              {"type": "paragraph", "text": "차트 1. 신청자 수, 단위: 명", "source": caption_source},
              {"type": "paragraph", "text": "뒤 원문", "source": source}]
    monkeypatch.setattr(hwp, "read_document", lambda *_: {"blocks": blocks, "binaries": [], "page_basis": "rhwp_layout"})
    result = hwp.extract_hwp_structured(b"source", "안내.hwpx", assets_root=tmp_path)
    stored = result["markdown"]
    assert stored.index("신청 집계") < stored.index("<차트 원문:") < stored.index("차트 1.") < stored.index("뒤 원문")
    assert stored.count("차트 1.") == 1
    assert result["quality"]["chartReviewCount"] == 0
    chunks = prepare_document_chunks("공지", "", [{"name": "안내.hwpx", "document": result["document"]}],
                                     chunk_size=100, chunk_overlap=20, include_provenance=True)
    values = [c for c in chunks if any(s["kind"] == "chart_original" for s in c[4]["spans"])]
    assert len(values) == 1
    assert all(f"| 연도{i} | {i} |" in values[0][1] for i in range(40))
    for _, content, _, _, metadata in values:
        assert "제목: 신청 인원" in content and "신청 인원(명)" in content
        assert "신청 집계" in content and "차트 1." in content
        assert metadata["page_start"] == 2
        raw = content[metadata["content_offset"]:]
        for span in metadata["spans"]:
            assert raw[span["start"]:span["end"]] == stored[span["source_start"]:span["source_end"]]
        assert all(s["chart_context"]["metadataStatus"] == "parsed" for s in metadata["spans"] if "chart_context" in s)
    assert all(s["origin"] == "extracted" for s in result["document"]["blocks"])


def test_context_does_not_cross_cells_pages_or_another_chart():
    a = {"section_index": 0, "page_start": 1, "page_end": 1, "path": []}
    b = {**a, "page_start": 2, "page_end": 2}
    chart = {"type": "chart", "dataStatus": "parsed", "source": a}
    next_chart = {"type": "chart", "dataStatus": "parsed", "source": a}
    blocks = [{"type": "paragraph", "text": "다른 페이지", "source": b}, chart, next_chart,
              {"type": "table", "cells": [{"blocks": [{"type": "paragraph", "text": "다른 셀 원문", "source": a}]},
                                           {"blocks": [{"type": "chart", "dataStatus": "parsed", "source": a}]}]}]
    contexts = prepare_chart_contexts(blocks, "a"*64)
    assert len(contexts) == 3 and len({c["id"] for c in contexts}) == 3
    assert all("before" not in c and "after" not in c for c in contexts)


def test_readable_xml_with_no_title_or_axis_heading_keeps_context_without_false_failure(tmp_path, monkeypatch):
    from xml.etree import ElementTree as ET
    from extractors.hwp_charts import NS
    root = ET.fromstring(semantic_xml())
    node = root.find("c:chart", NS)
    node.remove(node.find("c:title", NS))
    plot = node.find("c:plotArea", NS)
    for axis in list(plot):
        if axis.tag.rsplit("}", 1)[-1] in {"catAx", "valAx"}:
            plot.remove(axis)
    group = plot.find("c:lineChart", NS)
    for axis_id in group.findall("c:axId", NS):
        group.remove(axis_id)
    chart = parse_chart_xml(ET.tostring(root, encoding="unicode"))
    assert chart["metadataStatus"] == "parsed"
    chart.update(type="chart", source={"section_index": 0, "page_start": 1, "page_end": 1})
    monkeypatch.setattr(hwp, "read_document", lambda *_: {"blocks": [chart], "binaries": []})
    result = hwp.extract_hwp_structured(b"source", "test.hwpx", assets_root=tmp_path)
    assert result["quality"]["chartDataReviewCount"] == 0 and result["quality"]["chartMetadataReviewCount"] == 0
    assert result["quality"]["chartContextReviewCount"] == 0 and not result["review_required"]
    assert result["review_reasons"] == []
    assert chart["contextStatus"] == "heading_not_present"
    assert "제목: 없음" in result["markdown"]
    assert "주변 본문·캡션 원문과 함께 확인" not in result["markdown"]
    assert "축: 차트 XML 내 미기재" not in result["markdown"]


def test_empty_formatting_titles_are_absent_but_uncached_axis_references_stay_unavailable():
    xml = semantic_xml().replace('<c:title><c:tx><c:rich><a:p><a:r><a:t>신청 인원</a:t></a:r></a:p></c:rich></c:tx></c:title>',
                                 '<c:title><c:layout/><c:txPr><a:bodyPr/><a:p><a:endParaRPr/></a:p></c:txPr></c:title>')
    chart = parse_chart_xml(xml)
    assert chart["metadataFields"]["title"] == "not_present"
    assert chart["metadataStatus"] == "parsed"
    assert "제목: 없음" in chart_original_text(chart)
    xml = xml.replace('<c:strRef><c:strCache>', '<c:strRef><c:f>Sheet1!$A$2</c:f><c:strCache>')
    xml = xml.replace('<c:pt idx="0"><c:v>연도</c:v></c:pt>', '<c:ptCount val="0"/>')
    chart = parse_chart_xml(xml)
    assert chart["axes"][0]["labelStatus"] == "unavailable"
    assert chart["metadataStatus"] == "partial"


def test_original_chart_types_and_nested_options_survive_without_translated_names():
    xml = semantic_xml().replace('c:lineChart', 'c:bar3DChart').replace('<c:bar3DChart>',
        '<c:bar3DChart custom="unchanged"><c:barDir val="col"/><c:grouping val="stacked"/>'
        '<c:unfamiliarOption><c:setting val="futureValue"/></c:unfamiliarOption>')
    chart = parse_chart_xml(xml)
    assert chart["chartType"] == "bar3DChart"
    assert chart["series"][0]["chartType"] == "bar3DChart"
    assert chart["chartGroups"][0]["attributes"] == {"custom": "unchanged"}
    text = chart_original_text(chart)
    for value in ['차트 종류: bar3DChart',
                  '| 2023 | 10 |', '| 2025 | 30 |']:
        assert value in text
    assert all(v not in text for v in ['custom=unchanged', 'unfamiliarOption', 'grouping', 'barDir'])
    assert next(p for p in chart['chartGroups'][0]['properties'] if p['name'] == 'grouping')['attributes'] == {'val': 'stacked'}
    option = next(p for p in chart['chartGroups'][0]['properties'] if p['name'] == 'unfamiliarOption')
    assert option['children'][0]['attributes'] == {'val': 'futureValue'}
    assert all(value not in text for value in ['세로 막대', '누적', '3D 누적', '꺾은선'])
    assert all(node["name"] != "ser" for node in chart["chartGroups"][0]["properties"])


def test_unlisted_and_combined_chart_types_are_preserved_in_original_order():
    xml = semantic_xml().replace('c:lineChart', 'c:futureChart')
    chart = parse_chart_xml(xml)
    assert chart["chartType"] == "futureChart" and chart["dataStatus"] == "parsed"
    assert "차트 종류: futureChart" in chart_original_text(chart)
    # Different plot groups must not collapse into a generic translated kind.
    xml = xml.replace('</c:futureChart>', '</c:futureChart><c:pie3DChart/>')
    chart = parse_chart_xml(xml)
    assert chart["chartType"] == "futureChart,pie3DChart"
    assert [group["name"] for group in chart["chartGroups"]] == ['futureChart', 'pie3DChart']


def test_native_parser_kind_is_not_misrepresented_as_an_original_xml_tag():
    text = chart_original_text({"chartType": "Bar", "metadataStatus": "partial"})
    assert "차트 종류(파서 값): Bar" in text
    assert "가로 막대" not in text and "차트 종류: Bar" not in text


def test_axisless_chart_is_normal_and_unreadable_axes_still_show_failure():
    from xml.etree import ElementTree as ET
    from extractors.hwp_charts import NS
    root = ET.fromstring(semantic_xml().replace('c:lineChart', 'c:pieChart'))
    node = root.find('c:chart', NS)
    node.remove(node.find('c:title', NS))
    plot = node.find('c:plotArea', NS)
    for axis in list(plot):
        if axis.tag.rsplit('}', 1)[-1] in {'catAx', 'valAx'}:
            plot.remove(axis)
    group = plot.find('c:pieChart', NS)
    for axis_id in group.findall('c:axId', NS):
        group.remove(axis_id)
    chart = parse_chart_xml(ET.tostring(root, encoding='unicode'))
    text = chart_original_text(chart)
    assert chart['axes'] == [] and chart['metadataFields']['axes'] == 'not_present'
    assert '차트 종류: pieChart' in text and '학생 val' in text and '| 2023 | 10 |' in text
    assert '제목: 없음' in text
    assert '축:' not in text and '축 제목 없음' not in text and '확인할 것' not in text
    assert chart['metadataStatus'] == 'parsed'
    unknown = chart_original_text({'dataStatus': 'unavailable', 'metadataStatus': 'unavailable'})
    assert '축: 미확인' in unknown and '차트 의미 정보 추출 미완료' in unknown


def xy_xml():
    return '''<c:chartSpace xmlns:c="http://schemas.openxmlformats.org/drawingml/2006/chart"><c:chart>
    <c:plotArea><c:scatterChart><c:scatterStyle val="marker"/><c:varyColors val="0"/>
    <c:ser><c:tx><c:v>Y1 값</c:v></c:tx><c:xVal><c:numLit><c:ptCount val="2"/>
    <c:pt idx="0"><c:v>0.7</c:v></c:pt><c:pt idx="1"><c:v>1.8</c:v></c:pt></c:numLit></c:xVal>
    <c:yVal><c:numLit><c:formatCode>General</c:formatCode><c:ptCount val="2"/>
    <c:pt idx="0"><c:v>2.7</c:v></c:pt><c:pt idx="1"><c:v>3.2</c:v></c:pt></c:numLit></c:yVal></c:ser>
    <c:ser><c:tx><c:v>Y2 값</c:v></c:tx><c:xVal><c:numLit><c:ptCount val="2"/>
    <c:pt idx="1"><c:v>1.8</c:v></c:pt><c:pt idx="0"><c:v>0.7</c:v></c:pt></c:numLit></c:xVal>
    <c:yVal><c:numLit><c:ptCount val="2"/><c:pt idx="1"><c:v>2</c:v></c:pt>
    <c:pt idx="0"><c:v>1</c:v></c:pt></c:numLit></c:yVal></c:ser>
    <c:axId val="3611417"/><c:axId val="292065177"/></c:scatterChart>
    <c:valAx><c:axId val="3611417"/><c:axPos val="b"/><c:numFmt formatCode="General"/></c:valAx>
    <c:valAx><c:axId val="292065177"/><c:axPos val="l"/><c:numFmt formatCode="General"/></c:valAx>
    </c:plotArea><c:legend><c:legendPos val="r"/></c:legend></c:chart></c:chartSpace>'''


def test_retrieval_hides_cosmetic_settings_but_keeps_raw_metadata_and_xy_pairs():
    chart = parse_chart_xml(xy_xml())
    text = chart_original_text(chart)
    assert '| X | Y1 값 Y | Y2 값 Y |' in text
    assert '| 0.7 | 2.7 | 1 |' in text and '| 1.8 | 3.2 | 2 |' in text
    assert 'series:' not in text and '계열 이름:' not in text and '축:' not in text
    assert '축 제목: 원문에 없음' not in text
    assert all(v not in text for v in ['varyColors', 'axId', '3611417', '292065177', 'General', '범례:'])
    assert 'scatterStyle' not in text
    assert chart['axes'][0]['numberFormat'] == 'General'
    assert chart['series'][0]['axisIds'] == ['3611417', '292065177']
    assert chart['legend']['position'] == 'r'
    assert next(p for p in chart['chartGroups'][0]['properties'] if p['name'] == 'varyColors')['attributes'] == {'val': '0'}


def test_different_x_coordinates_or_axis_bindings_are_not_merged():
    chart = parse_chart_xml(xy_xml().replace('<c:pt idx="1"><c:v>1.8</c:v></c:pt><c:pt idx="0">', '<c:pt idx="1"><c:v>9</c:v></c:pt><c:pt idx="0">'))
    text = chart_original_text(chart)
    assert 'Y2 값 Y' in text and '| 9 | 2 |' in text and '| 1.8 | 3.2 |' in text
    chart = parse_chart_xml(xy_xml().replace('c:axId val="3611417"/><c:axId', 'c:axId val="missing"/><c:axId'))
    text = chart_original_text(chart)
    assert '축 연결: 미확인' in text and chart['metadataStatus'] == 'partial'
    assert 'missing' not in text


def test_combined_charts_keep_series_to_secondary_axis_relationships_without_raw_ids():
    xml = semantic_xml().replace('</c:lineChart>', '''</c:lineChart><c:barChart>
    <c:grouping val="percentStacked"/><c:ser><c:tx><c:v>비율</c:v></c:tx>
    <c:cat><c:strLit><c:pt idx="0"><c:v>2023</c:v></c:pt></c:strLit></c:cat>
    <c:val><c:numLit><c:ptCount val="1"/><c:pt idx="0"><c:v>25</c:v></c:pt></c:numLit></c:val>
    </c:ser><c:axId val="11"/><c:axId val="999"/></c:barChart>''').replace(
        '</c:plotArea>', '<c:valAx><c:axId val="999"/><c:axPos val="r"/><c:numFmt formatCode="0%"/></c:valAx></c:plotArea>')
    chart = parse_chart_xml(xml)
    text = chart_original_text(chart)
    assert '| 연도 | 학생 (lineChart) 신청 인원(명) |' in text
    assert '| 연도 | 비율 (barChart) val (valAx2) |' in text
    assert 'grouping' not in text
    assert chart['series'][0]['dataFields'][1]['axisIds'] == ['22']
    assert chart['series'][1]['dataFields'][1]['axisIds'] == ['999']
    assert 'valAx2 숫자 표시 형식: 0%' in text
    assert '999' not in text
    assert chart['series'][1]['axisIds'] == ['11', '999']


def test_declared_axis_types_are_kept_without_absent_title_noise_or_xy_inference():
    from xml.etree import ElementTree as ET
    from extractors.hwp_charts import NS
    for kind in ['areaChart', 'bar3DChart', 'radarChart']:
        root = ET.fromstring(semantic_xml().replace('c:lineChart', 'c:' + kind))
        plot = root.find('.//c:plotArea', NS)
        for node in plot:
            title = node.find('c:title', NS)
            if title is not None:
                node.remove(title)
        chart = parse_chart_xml(ET.tostring(root, encoding='unicode'))
        text = chart_original_text(chart)
        assert '| cat | 학생 val |' in text and '축:' not in text
        assert '축 1' not in text and '축 2' not in text and '제목: 원문에 없음' not in text
        assert 'X축' not in text and 'Y축' not in text
        assert chart['axes'][0]['type'] == 'catAx' and chart['axes'][0]['labelStatus'] == 'not_present'
        assert '제목: 신청 인원' in text and '| 2023 | 10 |' in text
        assert chart['metadataStatus'] == 'parsed'
    # The role comes from the original type, not the axis's XML order.
    chart['axes'].reverse()
    text = chart_original_text(chart)
    assert '| cat | 학생 val |' in text and '축:' not in text
    assert 'valAx 숫자 표시 형식' in text


def data_field(name, values, *, indices=None):
    indices = list(range(len(values))) if indices is None else indices
    return f'<c:{name}><c:numLit><c:ptCount val="{len(values)}"/>' + ''.join(
        f'<c:pt idx="{i}"><c:v>{value}</c:v></c:pt>' for i, value in zip(indices, values)) + f'</c:numLit></c:{name}>'


def bubble_xml(extra=""):
    return xy_xml().replace('c:scatterChart', 'c:bubbleChart').replace(
        '</c:yVal>', '</c:yVal>' + data_field('bubbleSize', ['10', '20']) + extra)


def test_bubble_size_and_unknown_extra_dimension_survive_without_inventing_axes():
    chart = parse_chart_xml(bubble_xml(data_field('zVal', ['-8', '0'])))
    assert chart['dataStatus'] == 'parsed'
    series = chart['series'][0]
    assert [f['name'] for f in series['dataFields']] == ['xVal', 'yVal', 'bubbleSize', 'zVal']
    assert [f['axisIds'] for f in series['dataFields']] == [['3611417'], ['292065177'], [], []]
    assert series['dataFields'][3]['points'][0]['value'] == '-8'
    text = chart_original_text(chart)
    assert '| X | Y1 값 Y | Y1 값 bubbleSize | Y1 값 zVal | Y2 값 Y | Y2 값 bubbleSize | Y2 값 zVal |' in text
    assert '| 0.7 | 2.7 | 10 | -8 | 1 | 10 | -8 |' in text
    # Different source ordering still joins by the original index, never position.
    assert '| 1.8 | 3.2 | 20 | 0 | 2 | 20 | 0 |' in text
    assert 'Z축' not in text and 'grouping' not in text


def test_multilevel_categories_preserve_sparse_levels_without_overwriting_or_filling():
    from xml.etree import ElementTree as ET
    from extractors.hwp_charts import NS
    root = ET.fromstring(semantic_xml())
    cat = root.find('.//c:ser/c:cat', NS)
    cat.clear()
    cat.append(ET.fromstring('''<c:multiLvlStrRef xmlns:c="http://schemas.openxmlformats.org/drawingml/2006/chart">
        <c:f>Sheet1!$A$1:$B$2</c:f><c:multiLvlStrCache><c:ptCount val="2"/>
        <c:lvl><c:pt idx="0"><c:v>상반기</c:v></c:pt><c:pt idx="2"><c:v>하반기</c:v></c:pt></c:lvl>
        <c:lvl><c:pt idx="0"><c:v>2026</c:v></c:pt></c:lvl>
        </c:multiLvlStrCache></c:multiLvlStrRef>'''))
    chart = parse_chart_xml(ET.tostring(root, encoding='unicode'))
    field = chart['series'][0]['dataFields'][0]
    assert chart['dataStatus'] == 'parsed' and chart['metadataStatus'] == 'parsed'
    assert field['formula'] == 'Sheet1!$A$1:$B$2'
    assert [[p['value'] for p in level['points']] for level in field['levels']] == [['상반기', '하반기'], ['2026']]
    text = chart_original_text(chart)
    assert '연도/level[0]' in text and '연도/level[1]' in text
    assert '| 상반기 | 2026 | 10 |' in text and '| 하반기 | 미기재 | 30 |' in text
    assert 'category' not in text  # No invented flattened category or hierarchy name.


def test_surface_depth_is_series_name_not_an_invented_z_coordinate():
    xml = semantic_xml().replace('c:lineChart', 'c:surface3DChart').replace(
        '<c:axId val="22"/></c:surface3DChart>', '<c:axId val="22"/><c:axId val="33"/></c:surface3DChart>').replace(
        '</c:plotArea>', '<c:serAx><c:axId val="33"/><c:axPos val="b"/></c:serAx></c:plotArea>')
    chart = parse_chart_xml(xml)
    assert chart['series'][0]['nameAxisIds'] == ['33']
    assert [f['axisIds'] for f in chart['series'][0]['dataFields']] == [['11'], ['22']]
    text = chart_original_text(chart)
    assert '학생 (serAx) 신청 인원(명)' in text
    assert 'zVal' not in text and 'Z축' not in text


def test_uncached_opaque_duplicate_and_invalid_data_stay_visible_and_require_review():
    cases = [
        ('<c:zVal><c:numRef><c:f>Sheet1!$A$1</c:f></c:numRef></c:zVal>', 'zVal'),
        ('<c:bubbleSize><c:unsupported value="secret"/></c:bubbleSize>', 'bubbleSize'),
        ('<c:futureCoordinates><c:v>123</c:v></c:futureCoordinates>', 'futureCoordinates'),
        (data_field('zVal', ['5', '6'], indices=[0, 0]), 'zVal'),
        (data_field('zVal', ['NaN', '7']), 'zVal'),
        ('<c:extLst><c:ext uri="future"><future:data xmlns:future="urn:future">12</future:data></c:ext></c:extLst>', 'extLst'),
    ]
    for payload, name in cases:
        chart = parse_chart_xml(semantic_xml().replace('</c:ser>', payload+'</c:ser>'))
        assert chart['dataStatus'] == 'partial'
        field = next(f for f in chart['series'][0]['dataFields'] if f['name'] == name)
        assert field['status'] != 'parsed' and field['source']['name'] == name
        text = chart_original_text(chart)
        assert f'{name}: 데이터 추출 미완료' in text
        assert '차트 원문 추출 미완료' in text
        if 'NaN' in payload:
            assert '| 2023 | 10 | NaN |' in text  # Raw invalid value is not a zero.
        if 'idx="0"' in payload and '>6<' in payload:
            assert '| 5 |' in text and '| 6 |' in text


def test_auxiliary_data_has_its_own_path_and_index_scope():
    extra = '<c:errBars><c:plus>' + data_field('ignored', ['2', '3']).replace('<c:ignored>', '').replace('</c:ignored>', '') + '</c:plus></c:errBars>'
    chart = parse_chart_xml(semantic_xml().replace('</c:ser>', extra+'</c:ser>'))
    field = chart['series'][0]['dataFields'][-1]
    assert field['path'] == 'errBars/plus' and field['axisIds'] == []
    text = chart_original_text(chart)
    assert '| 학생 errBars/plus |' in text and '| 3 |' in text
    assert '| 2023 | 10 |' in text


def test_ambiguous_and_missing_axes_do_not_get_guessed_from_xml_order():
    xml = xy_xml().replace('val="l"', 'val="b"')
    chart = parse_chart_xml(xml)
    assert chart['metadataStatus'] == 'partial'
    assert all(f['axisBindingStatus'] == 'unresolved' for s in chart['series'] for f in s['dataFields'])
    assert 'xVal (축 연결 미확인)' in chart_original_text(chart)
    xml = semantic_xml().replace('<c:axId val="11"/><c:axId val="22"/></c:lineChart>',
                                  '<c:axId val="missing"/><c:axId val="22"/></c:lineChart>')
    chart = parse_chart_xml(xml)
    assert chart['metadataStatus'] == 'partial'
    assert chart['series'][0]['dataFields'][0]['axisIds'] == []
    # Duplicate axis definitions must not masquerade as two valid references.
    xml = semantic_xml().replace('<c:valAx><c:axId val="22"/>', '<c:valAx><c:axId val="11"/>')
    chart = parse_chart_xml(xml)
    assert chart['metadataStatus'] == 'partial'
    assert all(not f['axisIds'] for f in chart['series'][0]['dataFields'])


def test_group_data_and_unreadable_cache_extensions_do_not_disappear():
    xml = semantic_xml().replace('</c:lineChart>', data_field('futureData', ['5', '6'])+'</c:lineChart>')
    chart = parse_chart_xml(xml)
    field = chart['chartGroups'][0]['dataFields'][0]
    assert field['name'] == 'futureData' and field['status'] == 'parsed'
    text = chart_original_text(chart)
    assert '| 그룹 1 (lineChart) futureData |' in text
    assert '| 5 |' in text and '| 6 |' in text
    xml = semantic_xml().replace('</c:numLit>', '<c:futureValues>99</c:futureValues></c:numLit>')
    chart = parse_chart_xml(xml)
    assert chart['dataStatus'] == 'partial'
    assert chart['series'][0]['dataFields'][1]['source']['children'][0]['children'][-1]['text'] == '99'


def test_missing_coordinate_and_category_indices_require_review_without_zero_fill():
    from xml.etree import ElementTree as ET
    from extractors.hwp_charts import NS
    root = ET.fromstring(bubble_xml())
    field = root.find('.//c:ser/c:bubbleSize/c:numLit', NS)
    field.remove(field.findall('c:pt', NS)[1])
    field.find('c:ptCount', NS).set('val', '1')
    chart = parse_chart_xml(ET.tostring(root, encoding='unicode'))
    assert chart['dataStatus'] == 'partial'
    assert '| 1.8 | 3.2 | 미기재 |' in chart_original_text(chart)
    xml = semantic_xml().replace('<c:pt idx="2"><c:v>2025</c:v></c:pt>', '')
    chart = parse_chart_xml(xml)
    assert chart['dataStatus'] == 'partial'
    assert '| 미기재 | 30 |' in chart_original_text(chart)


def test_extra_field_failure_propagates_through_document_quality(tmp_path, monkeypatch):
    source = {"section_index": 0, "page_start": 1, "page_end": 1}
    xml = semantic_xml().replace('</c:ser>', '<c:bubbleSize><c:numRef><c:f>Sheet1!A1</c:f></c:numRef></c:bubbleSize></c:ser>')
    chart = {"type": "chart", "source": source, **parse_chart_xml(xml)}
    monkeypatch.setattr(hwp, 'read_document', lambda *_: {'blocks': [chart], 'binaries': []})
    result = hwp.extract_hwp_structured(b'original', 'test.hwpx', assets_root=tmp_path)
    assert result['review_required']
    assert result['quality']['chartDataReviewCount'] == 1
    assert result['quality']['chartMetadataReviewCount'] == 0
    assert 'bubbleSize: 데이터 추출 미완료' in result['markdown']


def test_retrieval_omits_indices_and_source_labels_but_keeps_exact_index_matching():
    chart = parse_chart_xml(xy_xml())
    text = chart_original_text(chart)
    assert 'index' not in text and '(원문)' not in text and '(valAx)' not in text
    assert text.splitlines()[-4:] == [
        '| X | Y1 값 Y | Y2 값 Y |', '| --- | --- | --- |', '| 0.7 | 2.7 | 1 |', '| 1.8 | 3.2 | 2 |']
    assert [p['index'] for p in chart['series'][1]['dataFields'][0]['points']] == ['1', '0']
    assert chart['axes'][0]['type'] == chart['axes'][1]['type'] == 'valAx'
    assert chart['series'][1]['dataFields'][0]['axisIds'] == ['3611417']
    assert chart['series'][1]['dataFields'][1]['axisIds'] == ['292065177']
    text = chart_original_text(parse_chart_xml(semantic_xml()))
    assert '(원문)' not in text and '| index |' not in text
    assert '| 연도 | 학생 신청 인원(명) |' in text


def test_matching_categories_use_heading_columns_without_axis_or_series_boilerplate():
    from xml.etree import ElementTree as ET
    from copy import deepcopy
    from extractors.hwp_charts import NS
    root = ET.fromstring(semantic_xml())
    group = root.find('.//c:lineChart', NS)
    second = deepcopy(group.find('c:ser', NS))
    second.find('c:tx/c:v', NS).text = '졸업생'
    for p, value in zip(second.findall('c:val//c:pt', NS), ['8', '12']):
        p.find('c:v', NS).text = value
    group.insert(1, second)
    chart = parse_chart_xml(ET.tostring(root, encoding='unicode'))
    text = chart_original_text(chart)
    assert '| 연도 | 학생 신청 인원(명) | 졸업생 신청 인원(명) |' in text
    assert '| 2023 | 10 | 8 |' in text and '| 2025 | 30 | 12 |' in text
    assert all(v not in text for v in ['series:', '계열 이름:', '축:', 'catAx 제목:', 'valAx 제목:', '→'])
    assert [s['name'] for s in chart['series']] == ['학생', '졸업생']
    # A different category label at the same index is a different coordinate.
    second.find('c:cat//c:pt/c:v', NS).text = '2030'
    text = chart_original_text(parse_chart_xml(ET.tostring(root, encoding='unicode')))
    assert '| 2030 | 8 |' in text and '| 2023 | 10 |' in text
    assert '| 연도 | 학생 신청 인원(명) | 졸업생 신청 인원(명) |' not in text


def test_merge_preserves_equal_measure_columns_and_falls_back_for_extra_fields_or_formats():
    from xml.etree import ElementTree as ET
    from extractors.hwp_charts import NS
    root = ET.fromstring(xy_xml())
    series = root.findall('.//c:ser', NS)
    for point in series[1].findall('c:yVal//c:pt', NS):
        point.find('c:v', NS).text = {'0': '2.7', '1': '3.2'}[point.get('idx')]
    text = chart_original_text(parse_chart_xml(ET.tostring(root, encoding='unicode')))
    assert '| X | Y1 값 Y | Y2 값 Y |' in text
    assert '| 0.7 | 2.7 | 2.7 |' in text  # Equal measures still belong to separate series.
    series[1].append(ET.fromstring(data_field('zVal', ['5', '6']).replace('<c:zVal>', '<c:zVal xmlns:c="'+NS['c']+'">')))
    text = chart_original_text(parse_chart_xml(ET.tostring(root, encoding='unicode')))
    assert '| X | Y2 값 Y | Y2 값 zVal |' in text
    assert '| 1.8 | 3.2 | 6 |' in text
    assert '| X | Y1 값 Y | Y2 값 Y |' not in text
    xml = xy_xml().replace('<c:formatCode>General</c:formatCode>', '<c:formatCode>0%</c:formatCode>')
    text = chart_original_text(parse_chart_xml(xml))
    assert '| X | Y1 값 Y | Y2 값 Y |' not in text
    assert '숫자 표시 형식: 0%' in text


def test_duplicate_series_names_remain_distinct_in_column_headings():
    text = chart_original_text(parse_chart_xml(xy_xml().replace('Y2 값', 'Y1 값')))
    assert '| X | Y1 값 (계열 1) Y |' in text
    assert '| X | Y1 값 (계열 2) Y |' in text
    assert '| 0.7 | 2.7 |' in text and '| 0.7 | 1 |' in text
