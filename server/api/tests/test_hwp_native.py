import copy
import io
import json
from pathlib import Path

from PIL import Image
import pytest

from extractors import attachments, hwp_native
from extractors.rhwp_reader import read_document, REVISION


@pytest.mark.parametrize("extension", ["hwp", "hwpx"])
def test_blocks_preserve_table_chart_image_order_and_source_locations(tmp_path, monkeypatch, extension):
    output = io.BytesIO()
    Image.new("RGB", (180, 100), "red").save(output, "BMP")
    image_path = tmp_path / "BIN000A.bmp"
    image_path.write_bytes(output.getvalue())
    loc = {"section_index": 0, "paragraph_index": 1, "path": [{"kind": "cell", "row": 0, "column": 0}],
           "page_start": 2, "page_end": 2}
    nodes = [{"type": "paragraph", "text": "앞", "source": loc},
             {"type": "table", "rows": 1, "columns": 1, "source": loc, "cells": [
                 {"row": 0, "column": 0, "rowSpan": 1, "columnSpan": 1, "blocks": [
                     {"type": "image_reference", "binaryId": 10, "placement": "cell_background", "source": loc},
                     {"type": "paragraph", "text": "셀 원문", "source": loc}]}]},
             {"type": "chart", "chartType": "Area", "dataStatus": "parsed",
              "series": [{"name": "서울", "values": [4.3, 2.5]}], "source": loc},
             {"type": "paragraph", "text": "뒤", "source": loc}]
    before = copy.deepcopy(nodes)
    calls = []

    def reader(*args, **kwargs):
        assert kwargs["resolve_chart_data"] is True
        return {"blocks": nodes, "binaries": [{"binaryId": 10, "filename": image_path.name, "storage_path": str(image_path)}],
                "page_count": 2, "page_basis": "rhwp_layout"}

    def analyzer(content, mime, filename, context):
        assert mime == "image/png"
        with Image.open(io.BytesIO(content)) as image:
            assert image.tobytes() == Image.open(image_path).tobytes()
        calls.append(filename)
        return {"status": "complete", "description": "화살표 설명", "ocrText": "그림 글자"}

    monkeypatch.setattr(hwp_native, "read_document", reader)
    result = hwp_native.extract_hwp_native(b"original", "guide." + extension, assets_root=tmp_path / "assets",
                                          image_analyzer=analyzer, secondary_text="앞 셀 원문 뒤")
    text = result["text"]
    assert calls == [image_path.name]
    ref = nodes[1]["cells"][0]["blocks"][0]
    assert ref["binaryId"] == 10 and ref["image_analysis"]["description"] == "화살표 설명"
    assert nodes[1]["cells"][0]["blocks"][1] == before[1]["cells"][0]["blocks"][1]
    document = result["document"]
    assert document["content_format"] == "blocks"
    paragraph, table, chart, closing = document["blocks"]
    assert [block["kind"] for block in document["blocks"]] == ["text", "table", "chart", "text"]
    assert paragraph["text"] == "앞" and closing["text"] == "뒤"
    picture, caption = table["table"]["cells"][0]["blocks"]
    assert picture["kind"] == "figure" and picture["image"]["binary_id"] == 10
    assert caption["text"] == "셀 원문"
    assert all(block["page_start"] == 2 for block in document["blocks"])
    assert chart["chart_context"]["series"][0]["values"] == [4.3, 2.5]
    assert "화살표 설명" not in text and "그림 글자" not in text
    assert Path(result["original_path"]).read_bytes() == b"original"
    assert result["quality"]["textTokenF1"] == 1.0
    assert result["binary_assets"][0]["mime_type"] == "image/bmp"


def test_failed_generated_text_does_not_enter_retrieval(tmp_path, monkeypatch):
    path = tmp_path / "image.png"
    Image.new("RGB", (180, 100)).save(path)
    monkeypatch.setattr(hwp_native, "read_document", lambda *a, **k: {
        "blocks": [{"type": "image_reference", "binaryId": 1, "source": {}}],
        "binaries": [{"binaryId": 1, "filename": path.name, "storage_path": str(path)}]})
    result = hwp_native.extract_hwp_native(b"source", "guide.hwp", assets_root=tmp_path / "assets",
        image_analyzer=lambda *a: {"status": "failed", "description": "잘못된 설명", "error": "transport failed"})
    assert result["review_required"] and "잘못된 설명" not in result["text"]
    assert path.exists() and result["binary_assets"][0]["analysis"]["description"] == "잘못된 설명"


def test_unread_chart_is_marked_for_review_without_dumping_opaque_payload(tmp_path, monkeypatch):
    monkeypatch.setattr(hwp_native, "read_document", lambda *a, **k: {
        "blocks": [{"type": "chart", "chartType": "unknown", "dataStatus": "unavailable", "source": {}}],
        "binaries": []})
    result = hwp_native.extract_hwp_native(b"source", "chart.hwpx", assets_root=tmp_path)
    assert "chart_data_requires_review" in result["review_reasons"]
    assert "차트 원문 추출 미완료" in result["text"]
    assert '"dataStatus"' not in result["text"]


def test_excluded_decoration_does_not_enter_search_text():
    nodes = [{"type": "image_reference", "figure_marker": "[그림 1]", "source": {},
              "image_analysis": {"status": "complete", "imageDisposition": "excluded", "description": "꾸밈 아이콘"}},
             {"type": "paragraph", "text": "신청 안내", "source": {}}]
    text, spans = hwp_native.serialize_native_blocks(nodes, "source")
    assert text.strip() == "신청 안내"
    assert not any(s.get("figure_marker") for s in spans)


def test_attachment_route_retains_native_blocks_and_preview(tmp_path, monkeypatch):
    monkeypatch.setattr(attachments, "_document_assets_root", lambda: tmp_path)
    monkeypatch.setattr(attachments, "_download", lambda *a: b"source")
    monkeypatch.setattr(attachments, "_hwp5_ole_body_text", lambda *a: "")
    calls = []
    monkeypatch.setattr(attachments, "extract_hwp_native", lambda *a, **k: calls.append(a) or {
        "text": '원문\n\n', "structure_path": "structure.json",
        "text_path": "document.md", "quality": {}, "binary_assets": [], "original_path": "guide.hwp",
        "bundle_dir": str(tmp_path), "document": {"version":3,"content_format":"blocks","blocks":[{"kind":"text","text":"원문"}]}, "review_required": False, "review_reasons": []})
    text, meta = attachments.attachment_to_text({"filename": "guide.hwp", "download_url": "https://example.test/guide.hwp"}, object())
    assert calls and '원문' in text
    assert meta["markdown_path"] == "document.md"
    markdown = next(a for a in meta["derived_assets"] if a["kind"] == "attachment_hwp_markdown")
    assert markdown["mime_type"] == "text/markdown"
    assert not hasattr(attachments, "extract_hwp_structured")


def test_nested_merged_table_remains_atomic_and_searchable_with_original_parent():
    from bs4 import BeautifulSoup
    from embedding.embed import prepare_document_chunks
    from office_engine.blocks import answer_text, build
    loc = {"page_start": 2, "page_end": 3, "section_index": 0, "paragraph_index": 5}
    para = lambda text: {"type": "paragraph", "text": text, "source": loc}
    nested = {"type": "table", "rows": 1, "columns": 1, "source": loc,
              "cells": [{"row": 0, "column": 0, "rowSpan": 1, "columnSpan": 1, "blocks": [para("중첩 내용")]}]}
    table = {"type": "table", "rows": 3, "columns": 2, "source": loc, "cells": [
        {"row": 0, "column": 0, "rowSpan": 2, "columnSpan": 2, "blocks": [para("병합 제목"), nested]},
        {"row": 2, "column": 0, "rowSpan": 1, "columnSpan": 1, "blocks": [para("자료구조 CS201")]},
        {"row": 2, "column": 1, "rowSpan": 1, "columnSpan": 1, "blocks": [para("3학점 & <원문>")]}]}
    text, spans = hwp_native.serialize_native_blocks([para("앞 문맥"), table, para("뒤 문맥")], "abc")
    table_block = spans[1]
    markup = answer_text(table_block)
    soup = BeautifulSoup(markup, "html.parser")
    assert len(soup.find_all("table")) == 2
    merged = soup.find("td")
    assert merged["rowspan"] == "2" and merged["colspan"] == "2"
    assert "3학점 & <원문>" in soup.get_text()
    document = build(spans, filename="교과목.hwp")
    chunks = prepare_document_chunks("", "", [{"text": text, "name": "교과목.hwp", "document": document}],
                                     chunk_size=30, chunk_overlap=0, include_provenance=True)
    table_chunks = [chunk for chunk in chunks if any(span["kind"] == "table" for span in chunk[4]["spans"])]
    assert len(table_chunks) == 1 and "자료구조 CS201" in table_chunks[0][1]
    assert "중첩 내용" in table_chunks[0][1]
    assert table_chunks[0][4]["page_start"] == 2 and table_chunks[0][4]["page_end"] == 3


def test_raw_reader_does_not_resolve_charts(tmp_path, monkeypatch):
    from extractors import rhwp_reader, hwp_charts
    output = tmp_path / "native"
    output.mkdir()
    (output / "structure.json").write_text(json.dumps({"schema_version": 1, "revision": REVISION,
                                                     "blocks": [], "binaries": []}))
    monkeypatch.setattr(rhwp_reader, "_run", lambda *a: "")
    monkeypatch.setattr(hwp_charts, "resolve_charts", lambda *a: pytest.fail("formatter was invoked"))
    assert read_document(b"source", "guide.hwpx", output, paginate=False, resolve_chart_data=False)["blocks"] == []


def test_unavailable_secondary_audit_is_explicit_and_real_disagreement_still_warns(tmp_path, monkeypatch):
    monkeypatch.setattr(hwp_native, 'read_document', lambda *a, **k: {'blocks':[{'type':'paragraph','text':'실제 본문','source':{}}], 'binaries':[]})
    value = hwp_native.extract_hwp_native(b'source', 'a.hwp', assets_root=tmp_path,
        secondary_audit_reason='distribution_viewtext_not_audited')
    assert value['quality']['textTokenF1'] is None
    assert value['quality']['secondaryAudit'] == {'status':'unavailable','reason':'distribution_viewtext_not_audited'}
    assert 'hwp_cross_validation_below_threshold' not in value['review_reasons']
    mismatch = hwp_native.extract_hwp_native(b'other', 'b.hwp', assets_root=tmp_path, secondary_text='다른 내용')
    assert 'hwp_cross_validation_below_threshold' in mismatch['review_reasons']
