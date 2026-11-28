"""Render source pages without asking a language model to recreate them."""
from __future__ import annotations

import io
import zipfile
from xml.etree import ElementTree as ET
from pathlib import Path

import pymupdf
from PIL import Image, ImageOps

OFFICE = {".doc", ".xls", ".xlsx", ".docx", ".hwp", ".hwpx", ".ppt", ".pptx"}
IMAGES = {".png", ".jpg", ".jpeg", ".gif", ".bmp", ".webp"}
MAX_PAGES = 160


class PaginationUnavailable(ValueError):
    pass


def _count(value):
    return value if isinstance(value, int) and not isinstance(value, bool) and value > 0 else None


def pagination_metadata(filename, document):
    """Describe navigable units, without interpreting chunk positions as totals."""
    document = original_document_metadata(document)
    suffix = Path(filename or "").suffix.lower()
    slides = suffix in {".ppt", ".pptx"}
    paged = suffix in {".pdf", ".doc", ".docx", ".xls", ".xlsx", ".hwp", ".hwpx"} or suffix in IMAGES
    field = "slide_count" if slides else "page_count"
    total = _count(document.get(field)) if slides or paged else None
    # Word pagination belongs to the stored layout, HWP to rhwp's layout.
    if suffix in {".doc", ".docx", ".xls", ".xlsx"} and document.get("page_basis") != "libreoffice_layout":
        total = None
    if suffix in {".hwp", ".hwpx"} and document.get("page_basis") != "rhwp_layout":
        total = None
    status = "known" if total else "unknown" if slides or paged else "not_applicable"
    screen = suffix == ".pdf" or suffix in IMAGES or suffix in {".hwp", ".hwpx"} or (
        suffix in {".ppt", ".pptx", ".doc", ".docx", ".xls", ".xlsx"} and bool(document.get("view_sha256")))
    valid_view = document.get("pagination_status") != "view_count_mismatch"
    lookup = bool(total) and valid_view and (screen or suffix in {".hwp", ".hwpx"})
    result = {"count_status": status, "page_basis": document.get("page_basis"),
              "pagination_status": document.get("pagination_status"),
              "page_lookup_supported": lookup, "page_image_supported": bool(total) and valid_view and screen}
    if slides or paged:
        result[field] = total
    if status == "unknown":
        result["pagination_reason"] = "전체 페이지·슬라이드 수가 미확인입니다. 첨부 메타데이터를 갱신해야 합니다."
    elif not lookup:
        result["pagination_reason"] = "저장된 화면의 수가 원본과 다릅니다." if not valid_view else (
            "이 첨부는 페이지 단위 조회 대상이 아닙니다." if status == "not_applicable" else "저장된 페이지·슬라이드 화면이 없습니다.")
    return result


def validate_page_range(filename, document, start, end=None):
    """Reject unknown/out-of-bounds navigation before a renderer/native reader runs."""
    end = start if end is None else end
    if isinstance(start, bool) or isinstance(end, bool) or not isinstance(start, int) or not isinstance(end, int) or start < 1 or end < start or end-start >= 4:
        raise ValueError("한 번에 연속된 1–4페이지·슬라이드를 조회할 수 있습니다. 번호는 1부터 시작합니다.")
    metadata = pagination_metadata(filename, document)
    if not metadata["page_lookup_supported"]:
        raise PaginationUnavailable(metadata["pagination_reason"])
    total = metadata.get("slide_count") or metadata.get("page_count")
    if end > total:
        unit = "슬라이드" if "slide_count" in metadata else "페이지"
        raise ValueError(f"요청 범위를 벗어났습니다. 이 첨부는 전체 {total}{unit}입니다.")


def _check_total(filename, document, actual):
    if document is not None:
        metadata = pagination_metadata(filename, document)
        expected = metadata.get("slide_count") or metadata.get("page_count")
        if expected is not None and expected != actual:
            raise PaginationUnavailable("저장된 전체 수와 실제 문서의 전체 수가 다릅니다. 첨부 메타데이터를 갱신해야 합니다.")


def original_document_metadata(document):
    """Return the current stored page metadata."""
    result = dict(document or {})
    if result.get("page_basis") == "converted":
        for key in ("page_basis", "page_count", "view_sha256"):
            result.pop(key, None)
        result["blocks"] = [
            {key: value for key, value in block.items()
             if key not in {"page_start", "page_end", "location_method"}}
            for block in result.get("blocks", [])
        ]
    return result


def source_document_locations(data, filename, document, *, view_data=None, native=False):
    """Count source/stored screens; never render, transcribe, or guess from blocks.

    Normal ingestion receives rhwp/LibreOffice totals with extraction. Missing
    PPT totals use the shared Office engine; HWP repair runs in the offline backfill.
    """
    suffix = Path(filename).suffix.lower()
    result = original_document_metadata(document)
    result.pop("count_error", None)
    result.pop("pagination_reason", None)
    try:
        if suffix == ".pdf":
            with pymupdf.open(stream=data, filetype="pdf") as source:
                result.update(page_count=len(source), page_basis="original", pagination_status="available")
        elif suffix in IMAGES:
            with Image.open(io.BytesIO(data)):
                result.update(page_count=1, page_basis="image", pagination_status="available")
        elif suffix in {".ppt", ".pptx"}:
            result.pop("page_count", None)
            result.update(page_basis="slide", pagination_status="available" if result.get("view_sha256") else "source_locations_only")
            if suffix == ".pptx":
                with zipfile.ZipFile(io.BytesIO(data)) as archive:
                    root=ET.fromstring(archive.read('ppt/presentation.xml'))
                ns='{http://schemas.openxmlformats.org/presentationml/2006/main}'
                result["slide_count"] = len(root.findall(ns+'sldIdLst/'+ns+'sldId'))
            elif not _count(result.get("slide_count")):
                if native:
                    import tempfile
                    from extractors.office_render import _legacy_slide_count
                    with tempfile.TemporaryDirectory(prefix="knu-slide-count-") as temporary:
                        source = Path(temporary) / "source.ppt"
                        source.write_bytes(data)
                        result["slide_count"] = _legacy_slide_count(source)
        elif suffix in {".doc", ".docx", ".xls", ".xlsx"}:
            if result.get("page_basis") == "libreoffice_layout":
                result["pagination_status"] = "available"
            else:
                result.update(page_count=None, pagination_status="source_locations_only")
        elif suffix in {".hwp", ".hwpx"}:
            if native and not pagination_metadata(filename, result).get("page_count"):
                from extractors.rhwp_reader import query_pages
                result.update(page_count=query_pages(data, filename, 1, 1)["page_count"], page_basis="rhwp_layout")
            result["pagination_status"] = "computed_unverified" if result.get("page_basis") == "rhwp_layout" else "source_locations_only"
        elif suffix in OFFICE:
            result["pagination_status"] = "source_locations_only"
        if view_data is not None and suffix in {".ppt", ".pptx", ".doc", ".docx", ".xls", ".xlsx"}:
            with pymupdf.open(stream=view_data, filetype="pdf") as view:
                if suffix in {".doc", ".docx", ".xls", ".xlsx"}:
                    result.update(page_count=len(view), page_basis="libreoffice_layout", pagination_status="available")
                elif result.get("slide_count") != len(view):
                    result["pagination_status"] = "view_count_mismatch"
    except Exception as error:
        # Extraction failure must not remove the original or fabricate a total.
        result["slide_count" if suffix in {".ppt", ".pptx"} else "page_count"] = None
        result["pagination_status"] = "count_failed"
        result["count_error"] = type(error).__name__
    result.update(pagination_metadata(filename, result))
    return result


def read_pages(data, filename, start, end=None, *, document=None, view_data=None):
    """Read computed HWP/HWPX text or original PDF/image pages without conversion."""
    end = start if end is None else end
    if Path(filename).suffix.lower() not in {".hwp", ".hwpx"}:
        return render_pages(data, filename, start, end, document=document, view_data=view_data)
    if isinstance(start, bool) or isinstance(end, bool) or not isinstance(start, int) or not isinstance(end, int) or start < 1 or end < start or end-start >= 4:
        raise ValueError("한 번에 연속된 1–4페이지를 조회할 수 있습니다.")
    from extractors.rhwp_reader import query_pages
    try:
        result = query_pages(data, filename, start, end, images=True)
    except RuntimeError as error:
        raise PaginationUnavailable(str(error)) from error
    _check_total(filename, document, result["page_count"])
    for page in result["pages"]:
        page["blocks"] = [b for b in (document or {}).get("blocks") or []
                          if b.get("page_start") is not None and b["page_start"] <= page["page"] <= (b.get("page_end") or b["page_start"])]
        page["pagination_status"] = "computed_unverified"
    return result["pages"], result["page_count"]


def render_pages(data, filename, start, end=None, *, document=None, view_data=None):
    end = start if end is None else end
    if isinstance(start, bool) or not isinstance(start, int) or not isinstance(end, int) or start < 1 or end < start or end-start >= 4:
        raise ValueError("한 번에 연속된 1–4페이지를 조회할 수 있습니다. 페이지 번호는 1부터 시작합니다.")
    suffix = Path(filename).suffix.lower()
    if suffix in IMAGES:
        if start != 1 or end != 1:
            raise ValueError("이미지는 1페이지만 조회할 수 있습니다.")
        with Image.open(io.BytesIO(data)) as opened:
            image = ImageOps.exif_transpose(opened).convert("RGB")
            image.thumbnail((2048, 2048))
            output = io.BytesIO()
            image.save(output, "PNG")
        return [{"page": 1, "page_basis": "image", "image": output.getvalue(), "text": "", "blocks": (document or {}).get("blocks", [])}], 1
    if suffix in {".ppt", ".pptx", ".doc", ".docx", ".xls", ".xlsx"} and view_data is not None:
        raw, basis = bytes(view_data), "slide" if suffix in {".ppt", ".pptx"} else "libreoffice_layout"
    elif suffix == ".pdf":
        raw, basis = bytes(data), "original"
    else:
        raise PaginationUnavailable("이 첨부파일의 저장된 페이지 화면이 없습니다. 원본 파일과 추출 블록은 보존됩니다.")
    pages = []
    from parsers.pdf_structure import analyze_pdf_structure
    structure = analyze_pdf_structure(raw) if basis == "original" else None
    with pymupdf.open(stream=raw, filetype="pdf") as view:
        total = len(view)
        _check_total(filename, document, total)
        if not len(view) or end > len(view):
            raise ValueError("요청한 페이지가 없습니다. 문서의 페이지 범위를 확인하세요.")
        for number in range(start, end+1):
            page = view[number-1]
            scale = min(2, 2048/max(page.rect.width, page.rect.height))
            image = page.get_pixmap(matrix=pymupdf.Matrix(scale, scale), alpha=False).tobytes("png")
            blocks = [b for b in (document or {}).get("blocks", [])
                      if (b.get("page_start") is not None and b["page_start"] <= number <= (b.get("page_end") or b["page_start"]))
                      or (b.get("slide_number") == number and suffix in {".ppt", ".pptx"})]
            pages.append({"slide_number" if basis == "slide" else "page": number, "page_basis": basis, "image": image,
                          "text": "\n".join(b["text"] for b in blocks if b.get("origin") == "extracted")
                          or (page.get_text() if not structure or not structure["pages"][number-1]["fullPageRaster"] else ""),
                          "blocks": blocks})
    return pages, total
