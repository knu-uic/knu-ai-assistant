import asyncio
import io
import zipfile

import pymupdf
import pytest
from PIL import Image

from extractors.attachment_pages import (
    pagination_metadata, source_document_locations, validate_page_range,
    render_pages, PaginationUnavailable,
)


def pdf(count):
    with pymupdf.open() as document:
        for _ in range(count):
            document.new_page()
        return document.tobytes()


def presentation(count):
    output = io.BytesIO()
    with zipfile.ZipFile(output, "w") as archive:
        archive.writestr("ppt/presentation.xml", '<p:presentation xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"><p:sldIdLst>' +
                         ''.join(f'<p:sldId id="{256+i}"/>' for i in range(count)) + '</p:sldIdLst></p:presentation>')
    return output.getvalue()


def test_800_page_total_is_counted_without_rendering_or_scanning(monkeypatch):
    monkeypatch.setattr(pymupdf.Page, "get_pixmap", lambda *_a, **_k: pytest.fail("counting must not render"))
    monkeypatch.setattr(pymupdf.Page, "get_text", lambda *_a, **_k: pytest.fail("counting must not transcribe"))
    result = source_document_locations(pdf(800), "large.pdf", {})
    assert result["page_count"] == 800 and result["count_status"] == "known"
    validate_page_range("large.pdf", result, 797, 800)
    with pytest.raises(ValueError, match="전체 800페이지"):
        validate_page_range("large.pdf", result, 801)


def test_slide_total_comes_from_presentation_not_extracted_text_or_page_fields():
    result = source_document_locations(presentation(3), "blank-tail.pptx", {
        "page_count": 99, "blocks": [{"slide_number": 1, "text": "only the first slide has text"}]})
    assert result["slide_count"] == 3 and "page_count" not in result
    assert result["count_status"] == "known" and not result["page_lookup_supported"]
    result["view_sha256"] = "a" * 64
    validate_page_range("blank-tail.pptx", result, 3)


def test_view_mismatch_cannot_be_used_for_slide_navigation():
    result = source_document_locations(presentation(3), "slides.pptx", {"view_sha256": "a" * 64}, view_data=pdf(2))
    assert result["slide_count"] == 3 and result["pagination_status"] == "view_count_mismatch"
    with pytest.raises(PaginationUnavailable, match="원본과 다릅니다"):
        validate_page_range("slides.pptx", result, 1)


def test_word_count_is_based_on_saved_layout_not_app_statistics():
    document = {"page_count": 99, "page_basis": None, "blocks": [{"section_index": 5}]}
    result = source_document_locations(b"original", "notice.docx", document)
    assert result["page_count"] is None and result["count_status"] == "unknown"
    with pytest.raises(PaginationUnavailable, match="전체 페이지"):
        validate_page_range("notice.docx", result, 1)
    result = source_document_locations(b"original", "notice.docx", {"view_sha256": "a" * 64}, view_data=pdf(2))
    assert result["page_count"] == 2 and result["page_basis"] == "libreoffice_layout"
    assert result["page_lookup_supported"]


@pytest.mark.parametrize("extension", ["hwp", "hwpx"])
def test_hwp_requires_rhwp_total_and_keeps_its_unverified_basis(extension):
    filename = f"notice.{extension}"
    known = source_document_locations(b"original", filename, {"page_count": 8, "page_basis": "rhwp_layout"})
    assert known["count_status"] == "known" and known["pagination_status"] == "computed_unverified"
    validate_page_range(filename, known, 8)
    unknown = source_document_locations(b"original", filename, {"blocks": [{"page_end": 8}]})
    with pytest.raises(PaginationUnavailable):
        validate_page_range(filename, unknown, 1)


def test_offline_native_backfill_gets_total_without_rendering(monkeypatch):
    from extractors import rhwp_reader
    monkeypatch.setattr(rhwp_reader, "query_pages", lambda *_: {"page_count": 8, "pages": []})
    result = source_document_locations(b"original", "old.hwp", {}, native=True)
    assert result["page_count"] == 8 and result["count_status"] == "known"


def test_image_is_one_page_and_excel_has_no_invented_page_count():
    output = io.BytesIO()
    Image.new("RGB", (12, 12)).save(output, "PNG")
    image = source_document_locations(output.getvalue(), "notice.png", {})
    assert image["page_count"] == 1 and image["page_image_supported"]
    excel = pagination_metadata("data.xlsx", {"page_count": 99})
    assert excel["count_status"] == "unknown" and excel["page_count"] is None
    assert not excel["page_lookup_supported"]


@pytest.mark.parametrize("count", [None, 0, -1, True, "12"])
def test_invalid_counts_do_not_allow_page_navigation(count):
    metadata = pagination_metadata("notice.pdf", {"page_count": count})
    assert metadata["count_status"] == "unknown" and not metadata["page_lookup_supported"]


def test_stale_stored_count_is_rejected_before_page_pixels_are_returned():
    with pytest.raises(PaginationUnavailable, match="실제"):
        render_pages(pdf(2), "notice.pdf", 1, document={"page_count": 3})


def test_native_office_reports_blank_and_hidden_slides_in_total(tmp_path):
    from pptx import Presentation
    from extractors.office import read_office
    deck = Presentation()
    for _ in range(3):
        deck.slides.add_slide(deck.slide_layouts[6])
    deck.slides[1]._element.set("show", "0")
    output = io.BytesIO()
    deck.save(output)
    result = read_office(output.getvalue(), "blank-tail.pptx", tmp_path)
    assert result["document"]["slide_count"] == 3 and "page_count" not in result["document"]


@pytest.mark.parametrize("count,start", [(None, 1), (12, 13)])
def test_app_tool_rejects_unknown_or_outside_range_without_calling_page_reader(monkeypatch, count, start):
    from extractors import attachment_pages
    from api.document_tools import DOCUMENT_TOOLS
    monkeypatch.setattr("adapters.knu_documents.load_attachment", lambda _: {
        "attachment_id": 40, "filename": "notice.pdf", "data": b"original", "view_data": None,
        "document": {"page_count": count, "page_basis": "original"}})
    monkeypatch.setattr(attachment_pages, "read_pages", lambda *_a, **_k: pytest.fail("reader must not run"))
    async def run():
        tool = DOCUMENT_TOOLS["documents_get_pages"]
        return await tool.run({"file_ref": "knu:file:40", "page_start": start})
    result = asyncio.run(run()).structured_content
    assert result["status"] == "unavailable" and result["reason"]


def test_whole_source_total_survives_chunking_and_llm_projection():
    from extractors.source_document import build_document, source_units
    from retrieval.evidence import compact_source
    document = build_document("[PDF 2페이지]\n여기에 해당 청크", filename="notice.pdf", page_count=12)
    _, source = next(source_units(document))
    result = compact_source(source)
    assert result["page_count"] == 12 and result["page_start"] == 2 and result["count_status"] == "known"
