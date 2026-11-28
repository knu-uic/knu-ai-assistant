import base64
import io
import json
import zipfile

import pymupdf
import pytest
from fastapi.testclient import TestClient
from PIL import Image

from embedding.embed import prepare_document_chunks
from extractors.source_document import build_document, source_units
from extractors.attachment_pages import render_pages, source_document_locations, PaginationUnavailable


def pdf():
    with pymupdf.open() as document:
        for text in ("First page: application", "Second page: eligibility"):
            document.new_page().insert_text((40, 50), text)
        return document.tobytes()


def test_zip_attachment_extracts_first_supported_entry_per_name_in_archive_order(monkeypatch, tmp_path):
    from extractors import attachments

    output = io.BytesIO()
    with zipfile.ZipFile(output, "w") as archive:
        for name in ("포스터.txt", "포스터.PNG", "포스터.pdf", "부록/포스터.pdf", "신청서.pdf", "신청서.png"):
            archive.writestr(name, name.encode())
    raw = output.getvalue()
    monkeypatch.setattr(attachments, "_download", lambda *_: raw)
    monkeypatch.setattr(attachments, "_document_assets_root", lambda: tmp_path)
    calls = []

    def extract(name, data, *_):
        assert data == name.encode()
        calls.append(name)
        return f"[압축 내부 파일: {name}]\n본문"

    monkeypatch.setattr(attachments, "_zip_member_text", extract)
    text, meta = attachments.attachment_to_text({
        "filename": "안내.zip", "download_url": "https://example.test/notices/attachment.zip",
    }, None)

    assert calls == ["포스터.PNG", "부록/포스터.pdf", "신청서.pdf"]
    assert "[압축 내부 파일: 포스터.pdf]" not in text
    assert "신청서.png" not in meta["extracted_text"]
    assert meta["raw_bytes"] == raw


def test_every_chunk_has_exact_attachment_page_and_source_spans():
    text = "[PDF 1페이지]\n" + "앞쪽 내용 " * 50 + "\n\n[PDF 2페이지]\n" + "신청 자격 " * 50
    doc = build_document(text, filename="안내.pdf", source_digest="a"*64)
    chunks = prepare_document_chunks("장학금", "본문", [{"name":"안내.pdf", "text":text,"document":doc}],
                                     chunk_size=110, chunk_overlap=20, include_provenance=True)
    attachments = [c for c in chunks if c[2] == "attachment"]
    assert len(attachments) > 4
    assert {c[4]["page_start"] for c in attachments} == {1, 2}
    for _, content, _, name, source in attachments:
        assert name == "안내.pdf" and source["sha256"] == "a"*64
        assert source["page_start"] == source["page_end"]
        raw = content[source["content_offset"]:]
        for span in source["spans"]:
            assert raw[span["start"]:span["end"]] == text[span["source_start"]:span["source_end"]]
        assert not ("앞쪽 내용" in raw and "신청 자격" in raw)


def test_original_and_description_stay_between_surrounding_body():
    text = "앞 문단\n\n[본문 그림 1]\n[그림 원문] OCR 원문\n[그림 설명] 그림의 의미\n\n뒤 문단"
    doc = build_document(text, format_name="html")
    assert "".join(block["text"] for block in doc["blocks"]) == text
    assert [b["kind"] for b in doc["blocks"]] == ["text", "figure", "figure_ocr", "visual_description", "text"]
    assert doc["blocks"][3]["origin"] == "generated"
    chunks = prepare_document_chunks("공지", text, [{"name":"__body__ · 그림1", "text":"[본문 그림 1]\n그림의 의미", "type":"body_figure"}], include_provenance=True)
    assert all(c[2] == "body" for c in chunks)
    assert chunks[0][1].index("앞 문단") < chunks[0][1].index("그림의 의미") < chunks[0][1].index("뒤 문단")


def test_section_or_paragraph_number_is_never_a_page():
    doc = build_document("section2\n문단 3\n신청 안내", filename="안내.hwpx")
    assert all(b["page_start"] is None for b in doc["blocks"])
    assert next(source_units(doc))[1]["page_basis"] is None


def test_attachment_id_binding_requires_matching_hash_and_filename():
    from db.documents import bind_chunk_source
    source = {"filename":"안내.pdf", "sha256":"a"*64,"spans":[{"figure_marker":"[그림 1 · unique]"}]}
    assets = [(10,"attachment_pdf","안내.pdf",{},"https://example.test/file","a"*64),
              (11,"attachment_pdf","안내.pdf",{},"https://example.test/other","b"*64),
              (12,"attachment_document_image","figure.png",{"figure":{"marker":"[그림 1 · unique]"}},"url","c"*64)]
    result, aid = bind_chunk_source(source, assets)
    assert aid == 10 and result["spans"][0]["figure_asset_id"] == 12
    assert result["download_url"] == "/api/notice-attachments/10/content"
    assert bind_chunk_source({**source,"sha256":"missing"}, assets)[1] is None
    assert bind_chunk_source(source, assets+[assets[0]])[1] is None






def test_second_page_lookup_returns_second_original_page():
    data = pdf()
    pages, count = render_pages(data, "안내.pdf", 2)
    assert count == 2 and "Second page" in pages[0]["text"] and "First page" not in pages[0]["text"]
    with Image.open(io.BytesIO(pages[0]["image"])) as image:
        assert image.width > 0 and image.height > 0
    assert pages[0]["page_basis"] == "original"
    for start, end in [(0,1),(2,1),(1,5),(3,3)]:
        with pytest.raises(ValueError):
            render_pages(data, "안내.pdf", start, end)


@pytest.mark.parametrize("extension", ["hwp", "hwpx", "docx", "ppt", "pptx"])
def test_source_location_lookup_never_launches_a_converter(monkeypatch, extension):
    import shutil
    import subprocess
    def forbidden(*_args, **_kwargs):
        pytest.fail("Office processing must not discover or launch a converter")
    monkeypatch.setattr(shutil, "which", forbidden)
    monkeypatch.setattr(subprocess, "run", forbidden)
    text = "[슬라이드 2]\n원문" if extension.startswith("ppt") else "section2 본문"
    document = build_document(text, filename=f"안내.{extension}")
    data = b"original"
    if extension == "pptx":
        output = io.BytesIO()
        with zipfile.ZipFile(output, "w") as archive:
            archive.writestr("ppt/presentation.xml", '<p:presentation xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"><p:sldIdLst><p:sldId id="256"/><p:sldId id="257"/></p:sldIdLst></p:presentation>')
        data = output.getvalue()
    result = source_document_locations(data, f"안내.{extension}", document)
    assert result["pagination_status"] == "source_locations_only"
    assert result["blocks"] == document["blocks"]
    assert result["blocks"][0]["page_start"] is None
    if extension.startswith("ppt"):
        assert result["blocks"][0]["slide_number"] == 2
    with pytest.raises(PaginationUnavailable, match="저장된 페이지 화면"):
        render_pages(b"original", f"안내.{extension}", 2, document=document)


def test_discontinued_conversion_locations_are_not_used_for_chunks():
    document = build_document("실제 원문", filename="안내.docx")
    document.update(page_basis="converted", page_count=2, view_sha256="old")
    document["blocks"][0].update(page_start=2, page_end=2, location_method="rendered_text_exact_match")
    chunks = prepare_document_chunks("공지", "", [{"name":"안내.docx", "text":"실제 원문", "document":document}], include_provenance=True)
    assert chunks[0][4]["page_start"] is None and chunks[0][4]["page_basis"] is None
    assert document["blocks"][0]["page_start"] == 2








def test_metadata_extraction_does_not_use_generated_dates_or_change_stored_order():
    from pipelines.refine import _llm_item
    description = "신청은 12월 31일까지이고 지원금은 100만원으로 추정된다."
    body = "앞 원문\n[본문 그림 1]\n[그림 원문] 실제 신청은 10월 20일까지\n[그림 설명] "+description+"\n\n뒤 원문"
    attachment = "[PDF 2페이지]\n실제 대상은 재학생\n[그림 설명] "+description
    item = {"body_content":body, "content":body,
            "assets":[{"extra":{"analysis":{"description":description}}}],
            "attachment_contents":[{"name":"안내.pdf","text":attachment,"document":build_document(attachment,filename="안내.pdf")}]}
    compact = _llm_item(item)
    assert "12월 31일" not in compact["content"] and "100만원" not in compact["content"]
    assert "10월 20일" in compact["content"]
    assert item["body_content"] == body and item["attachment_contents"][0]["text"] == attachment


def test_document_api_page_lookup_transmits_pixels_and_provenance(monkeypatch):
    from api.main import app
    monkeypatch.setattr("adapters.knu_documents.load_attachment", lambda _: {
        "attachment_id": 9, "filename": "안내.pdf",
        "notice_id": 3, "notice_url": "https://example.test/notice",
        "download_url": "/api/notice-attachments/9/content",
        "data": pdf(), "view_data": None, "document": {"page_count": 2, "page_basis": "original"}
    })
    with TestClient(app) as client:
        response = client.post("/api/document-data/pages",
                               json={"file_ref": "knu:file:9", "page_start": 2})
    assert response.status_code == 200, response.text
    result = response.json()
    assert result["pages"][0]["page"] == 2
    assert "Second page" in result["pages"][0]["text"]
    assert len(result["images"]) == 1
    assert base64.b64decode(result["images"][0]["data_base64"]).startswith(b"\x89PNG")


def test_evidence_metadata_survives_unified_retrieval_without_mutating_source(monkeypatch):
    from retrieval import hybrid
    source = {"asset_id":9,"filename":"안내.pdf","page_start":2,"page_end":2,"content_offset":0,
              "spans":[{"start":0,"end":20,"source_start":10,"source_end":30,"block_id":"b2"}]}
    row = ('u','안내','신청 자격',.9,None,None,None,'일반(기타)',[],[],'school','학교',
           'notice',None,'','','',[],'attachment','안내.pdf',9,source,3)
    monkeypatch.setattr(hybrid,'embed_query',lambda *_:[1.])
    monkeypatch.setattr(hybrid,'search_chunks',lambda *_a,**_k:[row])
    monkeypatch.setattr(hybrid,'rerank_scores',lambda *_:[.99])
    result=hybrid.search_documents('신청 자격')
    candidate=result['candidates'][0]
    assert candidate['attachment_id']==9 and candidate['source']['page_start']==2
    assert 'spans' not in candidate['source']
    assert source['spans'][0]['end']==20


def test_web_chat_forwards_page_pixels_in_both_model_protocols():
    from interfaces.http.client.chat import _tool_page_images
    from fastmcp.tools.tool import ToolResult
    from mcp.types import ImageContent, TextContent
    result = ToolResult(content=[TextContent(type="text", text="2페이지"),
                                 ImageContent(type="image",mimeType="image/png",data="actual-pixels")])
    chat = _tool_page_images(result)
    responses = _tool_page_images(result,responses=True)
    assert chat["content"][1]["image_url"]["url"] == "data:image/png;base64,actual-pixels"
    assert responses["content"][1]["image_url"] == "data:image/png;base64,actual-pixels"
    assert _tool_page_images(ToolResult(content=[TextContent(type="text",text="https://invented.test/image.png")])) is None


def test_source_separators_between_sheet_chart_and_figure_are_lossless():
    from extractors.source_document import build_document
    from embedding.embed import prepare_document_chunks
    text = '[Sheet: 판매]\n\n앞 원문\n<차트 원문:\n제목: 우유 판매량\n| 년도 | 판매량 |\n| --- | --- |\n| 2022 | 4.3 |\n>\n\n[그림 1]\n[그림 설명] 설명\n[그림 1 끝]\n\n뒤 원문\n[End Sheet: 판매]'
    document = build_document(text, filename='판매.xlsx')
    assert ''.join(b['text'] for b in document['blocks']) == text
    chunks = prepare_document_chunks('', '', [{'name':'판매.xlsx','document':document}], chunk_size=50, chunk_overlap=10, include_provenance=True)
    assert len(chunks) == 1 and chunks[0][1] == text
