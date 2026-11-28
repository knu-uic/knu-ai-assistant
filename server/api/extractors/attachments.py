"""공주대 공지 첨부파일/본문 이미지 → 텍스트 변환 어댑터.

각 어댑터는 실패 시 빈 문자열 또는 [실패 사유]를 돌려준다.
호출자는 결과를 본문에 그대로 이어 붙이면 된다.
"""
from model import get_llm
from extractors.image_analysis import (
    analyze_image, analysis_text, image_mime,
)
from parsers.pdf_structure import analyze_pdf_structure
from extractors.hwp_native import extract_hwp_native
from extractors.office import read_office

# --- 표준 라이브러리 ---
import io           # 바이트 데이터를 "파일처럼" 다루기 위한 BytesIO 용도 (zipfile/이미지 버퍼가 파일객체를 요구함)
import hashlib
import json
import zipfile      # HWPX 파일은 사실상 ZIP 컨테이너라서 직접 열어서 내부 XML을 꺼냄
import os
import re
import struct
import zlib
from pathlib import Path, PurePosixPath          # 파일 확장자와 ZIP 내부 경로
from typing import Callable
from xml.etree import ElementTree as ET        # HWPX 내부 XML 파싱

# --- 외부 라이브러리 ---
import olefile                                 # HWP 5.x OLE 컨테이너/압축 문단 직접 추출
from PIL import Image


# HWPX 본문(paragraph)의 XML 네임스페이스.
# 이 prefix를 붙여야 ElementTree가 <hp:t> 같은 텍스트 노드를 찾을 수 있다.
_HWPX_PARA_NS = "{http://www.hancom.co.kr/hwpml/2011/paragraph}"
_SUPPORTED_ZIP_EXTS = {".zip", ".pdf", ".doc", ".docx", ".hwpx", ".hwp", ".xlsx", ".xls", ".ppt", ".pptx", ".jpg", ".jpeg", ".png", ".gif"}
_MAX_ZIP_MEMBERS = 30
_MAX_ZIP_DEPTH = 2
_IMAGE_EXTS = {".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp"}


def _hwpx_raw_text(data: bytes) -> str:
    """hwpx 패키지(ZIP)의 Contents/section*.xml에서 <hp:t> 텍스트 노드를 모두 추출.

    원본 텍스트 교차 검증 전용이며 실제 정제/검색 입력에는 사용하지 않는다.
    """
    parts = []  # 모든 section에서 모은 텍스트 조각을 담을 버퍼

    # bytes를 파일처럼 감싸서 ZipFile에 넘긴다 (디스크에 저장하지 않고 메모리에서 처리)
    with zipfile.ZipFile(io.BytesIO(data)) as z:
        # HWPX 내부 구조: Contents/section0.xml, section1.xml, ... 식으로 본문이 분할 저장돼 있음
        # 페이지 순서를 맞추기 위해 정렬해서 순회한다
        names = sorted(
            n for n in z.namelist()
            if n.startswith("Contents/section") and n.endswith(".xml")
        )
        for name in names:
            # 해당 section XML을 읽어 트리로 파싱
            root = ET.fromstring(z.read(name))
            # <hp:t> = HWPX의 "text run" 노드. 실제 글자가 담긴 leaf 노드만 골라낸다
            for t in root.iter(f"{_HWPX_PARA_NS}t"):
                if t.text:  # 빈 노드는 스킵
                    parts.append(t.text)

    # 줄바꿈으로 이어붙여 단일 문자열로 반환 (앞뒤 공백 정리)
    return "\n".join(parts).strip()


def docx_bytes_to_text(data: bytes) -> str:
    return read_office(data, "document.docx", _document_assets_root())["text"]


def _analyze_image(image_bytes,mime,filename='',document_context=''):
    return analyze_image(image_bytes,mime,filename,document_context)


def _analyze_image_text(image_bytes: bytes, mime: str, filename: str = "", document_context: str = "") -> str:
    return analysis_text(_analyze_image(image_bytes, mime, filename, document_context))


def _download(url: str, context) -> bytes:
    """첨부 파일을 HTTP로 직접 받는다(브라우저 context의 쿠키/세션 공유). 실패 시 빈 바이트.

    download.do처럼 Content-Disposition: attachment 응답도 browser navigation 없이
    바이트로 받는다. page.goto는 그런 응답에서 navigation을 abort하며 예외를 던져
    받은 파일까지 버리므로 쓰지 않는다.
    """
    try:
        response = context.request.get(
            url,
            timeout=int(os.getenv("ATTACHMENT_DOWNLOAD_TIMEOUT_SECONDS", "180000")),
            fail_on_status_code=False,
        )
        if response.ok and response.body():
            return response.body()
        print(f"[download failed] {url} -> status={response.status}")
        return b""
    except Exception as e:
        print(f"[download failed] {url} -> {e}")
        return b""


def _pdf_bytes_full(data: bytes, structure: dict | None = None, *, extraction_info: dict | None = None) -> str:
    """Legacy text-only entry into the same page-routed PDF extractor."""
    text,meta=extract_pdf_bytes(data,'document.pdf')
    if extraction_info is not None:
        extraction_info.update(meta.get('native_pdf_analysis') or {
            key:meta['document'][key] for key in ('content_format','extraction_engine','table_structure_status')})
    return text


def pdf_extraction_identity() -> str:
    """Invalidate consumers' caches when the common extraction policy changes."""
    from parsers.pdf_engine import identity
    from parsers.pdf_structure import VERSION as STRUCTURE_VERSION
    from extractors.pdf_document import VERSION
    from api.document_model import enabled
    return hashlib.sha256(json.dumps({'version':VERSION,'structure':STRUCTURE_VERSION,'engine':identity(),'ocr_enabled':enabled()},sort_keys=True).encode()).hexdigest()


def extract_pdf_bytes(data: bytes, filename: str, *, source_url='', defer_notice_url=None,
                      progress_callback=None) -> tuple[str, dict]:
    """Common PDF extraction for notice attachments and curriculum documents.

    Raises on extraction failure; callers decide how to retain/review originals.
    Both routes preserve extracted HTML, source figures and page provenance.
    """
    from extractors.pdf_document import analyze_pdf
    structure=analyze_pdf_structure(data)
    meta={'kind':'attachment_pdf','filename':filename,'source_url':source_url,
          'mime_type':'application/pdf','raw_bytes':data,'pdf_structure':structure}
    import pymupdf
    with pymupdf.open(stream=data,filetype='pdf') as source:
        meta['native_page_texts']=[page.get_text(sort=True) if info['textType']=='native' else ''
                                  for page,info in zip(source,structure['pages'])]
    if defer_notice_url and structure['pageCount']>int(os.getenv('DOCUMENT_ASYNC_PAGE_THRESHOLD','32')):
        from db.document_jobs import resolve_or_queue
        structured=resolve_or_queue(data,filename,source_url,defer_notice_url,_document_assets_root())
    else:
        structured=analyze_pdf(data,filename,assets_root=_document_assets_root(),
            progress_callback=progress_callback,structure=structure)
    body=_attach_structured_figures(meta,structured)
    meta.update(extracted_text=body,document=structured['document'],review_required=structured['requiresReview'],
                page_analysis={'engine':structured['engine'],'pageCount':structure['pageCount']})
    if meta['review_required']:meta['review_reason']='document_page_extraction_requires_review'
    if structured['engine'] == 'pymupdf4llm':
        meta['native_pdf_analysis']={key:structured['document'][key] for key in ('content_format','extraction_engine','table_structure_status')}
        meta['native_pdf_analysis']['warnings']=structured['warnings']
    return body,meta


def _hwp_para_payload_to_text(payload: bytes) -> str:
    """HWP 5.x HWPTAG_PARA_TEXT payload에서 제어 문자를 빼고 글자만 복원."""
    units = struct.unpack(f"<{len(payload) // 2}H", payload[: len(payload) // 2 * 2])
    extended_controls = set(range(1, 10)) | set(range(11, 13)) | set(range(14, 24))
    out: list[str] = []
    index = 0
    while index < len(units):
        code = units[index]
        if code in extended_controls:
            if code == 9:
                out.append(" ")
            # 필드/표/그림 등 inline control은 8 UTF-16 code unit 고정 길이다.
            index += 8
            continue
        if code in (10, 13):
            out.append("\n")
        elif code in (24, 30, 31):
            out.append(" ")
        elif 0xD800 <= code <= 0xDBFF:
            if index + 1 < len(units) and 0xDC00 <= units[index + 1] <= 0xDFFF:
                low = units[index + 1]
                out.append(chr(0x10000 + ((code - 0xD800) << 10) + (low - 0xDC00)))
                index += 1
            else:
                out.append("\uFFFD")
        elif 0xDC00 <= code <= 0xDFFF:
            out.append("\uFFFD")
        elif code >= 32:
            out.append(chr(code))
        index += 1

    text = "".join(out).replace("\x00", " ")
    text = re.sub(r"[ \t\u3000]+", " ", text)
    text = re.sub(r" *\n *", "\n", text)
    return text.strip()


def _hwp_record_stream_text(stream: bytes) -> str:
    """HWP record stream의 HWPTAG_PARA_TEXT(tag 67) 레코드만 순서대로 추출."""
    paragraphs: list[str] = []
    offset = 0
    while offset + 4 <= len(stream):
        header = struct.unpack_from("<I", stream, offset)[0]
        offset += 4
        tag_id = header & 0x3FF
        size = (header >> 20) & 0xFFF
        if size == 0xFFF:
            if offset + 4 > len(stream):
                break
            size = struct.unpack_from("<I", stream, offset)[0]
            offset += 4
        if offset + size > len(stream):
            break
        payload = stream[offset : offset + size]
        offset += size
        if tag_id == 67:
            text = _hwp_para_payload_to_text(payload)
            if text:
                paragraphs.append(text)
    return "\n".join(paragraphs).strip()


def _hwp5_ole_body_text(data: bytes) -> str | None:
    """HWP 5.x OLE BodyText section을 직접 풀어 본문 추출."""
    with olefile.OleFileIO(io.BytesIO(data)) as document:
        if not document.exists("FileHeader"):
            return ""
        header = document.openstream("FileHeader").read()
        if len(header) < 40:
            return ""
        flags = struct.unpack_from("<I", header, 36)[0]
        # In distribution documents BodyText can contain a compatibility
        # notice, while rhwp reads the actual ViewText. They are not two
        # extractions of the same content and must not receive an F1 score.
        # Hancom HWP 5.0 FileHeader attributes, bit 2.
        if flags & (1 << 2):
            return None
        compressed = bool(flags & 1)
        section_names = [
            "/".join(parts)
            for parts in document.listdir()
            if len(parts) == 2
            and parts[0] == "BodyText"
            and parts[1].startswith("Section")
        ]
        section_names.sort(key=lambda name: int(name.rsplit("Section", 1)[1]))

        sections: list[str] = []
        for name in section_names:
            raw = document.openstream(name).read()
            try:
                stream = zlib.decompress(raw, -15) if compressed else raw
            except zlib.error:
                continue
            text = _hwp_record_stream_text(stream)
            if text:
                sections.append(text)
        return "\n".join(sections).strip()


def hwpx_bytes_to_text(data: bytes) -> str:
    """HWPX 원본을 공통 rhwp 파서로 읽는다."""
    from extractors.rhwp_reader import read_text
    return read_text(data, "attachment.hwpx")


def hwp_bytes_to_text(data: bytes, filename: str = "attachment.hwp") -> str:
    """HWP 원본을 공통 rhwp 파서로 읽는다."""
    from extractors.rhwp_reader import read_text
    return read_text(data, filename)


def _zip_member_text(
    member_name: str,
    data: bytes,
    source_url: str,
    context,
    include_xlsx: bool,
    depth: int,
) -> str:
    ext = Path(member_name.lower()).suffix
    label = f"[압축 내부 파일: {member_name}]"

    if ext == ".zip":
        nested = _zip_bytes_to_text(data, source_url, context, include_xlsx, depth + 1)
        return f"{label}\n{nested}" if nested else f"{label}\n(압축 내부 텍스트 없음)"

    if ext == ".pdf":
        return f"{label}\n{_pdf_bytes_full(data)}"

    if ext in {".doc", ".docx", ".ppt", ".pptx", ".xls", ".xlsx"}:
        return f"{label}\n{read_office(data, member_name, _document_assets_root())['text']}"

    if ext == ".hwpx":
        return f"{label}\n{hwpx_bytes_to_text(data)}"

    if ext == ".hwp":
        return f"{label}\n{hwp_bytes_to_text(data, member_name)}"

    if ext in _IMAGE_EXTS:
        mime = "image/png" if ext == ".png" else "image/jpeg"
        return f"{label}\n{_analyze_image_text(data, mime, member_name)}"

    return f"{label}\n(지원하지 않는 압축 내부 확장자, 건너뜀)"


def _zip_bytes_to_text(data: bytes, source_url: str, context, include_xlsx: bool, depth: int = 0) -> str:
    if depth > _MAX_ZIP_DEPTH:
        return "(ZIP 중첩 깊이 제한으로 내부 압축 해제 중단)"

    parts: list[str] = []
    if not data:
        return "(빈 ZIP 데이터)"
    with zipfile.ZipFile(io.BytesIO(data)) as z:
        members: dict[PurePosixPath, zipfile.ZipInfo] = {}
        for info in z.infolist():
            path = PurePosixPath(info.filename)
            if (info.is_dir() or "__MACOSX/" in info.filename or path.name.startswith(".")
                    or path.suffix.lower() not in _SUPPORTED_ZIP_EXTS):
                continue
            # Preserve ZIP order and distinguish files in separate folders.
            members.setdefault(path.with_suffix(""), info)

        for info in list(members.values())[:_MAX_ZIP_MEMBERS]:
            try:
                parts.append(
                    _zip_member_text(
                        info.filename,
                        z.read(info),
                        source_url,
                        context,
                        include_xlsx,
                        depth,
                    )
                )
            except Exception as e:
                parts.append(f"[압축 내부 파일: {info.filename}]\n(처리 실패: {e})")

        if len(members) > _MAX_ZIP_MEMBERS:
            parts.append(f"(ZIP 내부 파일 {len(members)}개 중 {_MAX_ZIP_MEMBERS}개만 처리)")

    return "\n\n".join(part for part in parts if part.strip()).strip()


# XLSX 첨부는 노이즈가 많아 기본은 임베딩 제외. 단 아래 키워드가 제목/본문에 보이면 활성화.
# 수강신청·교양·교과목 편성 같은 표 데이터가 핵심인 공지에서만 켜진다.
XLSX_KEYWORDS = ("교양", "수강신청", "교과목", "편성", "시간표", "강의계획", "개설")


def _trim_empty_tail(cells: list[str]) -> list[str]:
    """오른쪽 끝 빈 셀 제거. 엑셀은 사용 범위가 넓게 잡히는 일이 많다."""
    end = len(cells)
    while end > 0 and not cells[end - 1].strip():
        end -= 1
    return cells[:end]


def _looks_numeric_or_code(value: str) -> bool:
    s = value.strip().replace(",", "")
    if not s:
        return False
    if s.replace(".", "", 1).isdigit():
        return True
    # 2026-1, 3-3-0, 2009094 같은 학기/학점/코드형 값.
    compact = s.replace("-", "").replace(".", "").replace("/", "")
    return compact.isdigit()


def _looks_like_header(row: list[str], next_rows: list[list[str]]) -> bool:
    non_empty = [c.strip() for c in row if c.strip()]
    if len(non_empty) < 2:
        return False

    following_width = max(
        (sum(1 for c in r if c.strip()) for r in next_rows),
        default=0,
    )
    if following_width < 2:
        return False

    unique_ratio = len(set(non_empty)) / len(non_empty)
    textish_ratio = sum(not _looks_numeric_or_code(c) for c in non_empty) / len(non_empty)
    avg_len = sum(len(c) for c in non_empty) / len(non_empty)

    return unique_ratio >= 0.7 and textish_ratio >= 0.55 and avg_len <= 40


def _dedupe_headers(row: list[str]) -> list[str]:
    headers = []
    seen: dict[str, int] = {}
    for idx, cell in enumerate(row):
        base = cell.strip() or f"열{idx + 1}"
        seen[base] = seen.get(base, 0) + 1
        headers.append(base if seen[base] == 1 else f"{base}_{seen[base]}")
    return headers


def pptx_to_text(data: bytes) -> str:
    return read_office(data, "document.pptx", _document_assets_root())["text"]


def _figure_analyzer():
    # Structure extraction already supplied the picture's bounds. Only a whole
    # image attachment uses page layout; extracted pictures use the figure wire.
    def analyze(data,mime,filename='',context=''):
        return analyze_image(data,mime,filename,context,scope='figure')
    return analyze


def _document_assets_root() -> Path:
    from api.asset_workspaces import working_root
    return working_root(Path(
        os.getenv("DOCUMENT_ASSETS_ROOT")
        or os.getenv("HWP_ASSETS_ROOT", "data/assets")
    ))


def _attach_structured_figures(meta: dict, structured: dict) -> str:
    if structured.get("document"):
        meta["document"] = structured["document"]
    if structured.get("safe_partial"):
        meta["safe_partial"] = True
    meta["derived_assets"] = list(meta.get("derived_assets") or []) + list(
        structured.get("derived_assets") or []
    )
    meta["figure_contents"] = list(meta.get("figure_contents") or []) + list(
        structured.get("figure_contents") or []
    )
    meta["figure_bundle_dir"] = structured.get("bundle_dir")
    if structured.get("warnings"):
        meta["visual_analysis_status"] = "needs_review"
        meta["visual_analysis_warnings"] = structured["warnings"]
    pending = [asset.get("analysis") or {} for asset in structured.get("derived_assets") or []
               if (asset.get("analysis") or {}).get("status") == "blocked"]
    if pending:
        # Keep trustworthy native text searchable; only these images are pending.
        meta["visual_analysis_status"] = "blocked"
        meta["visual_analysis_notice"] = pending[0].get("error")
    return str(structured.get("text") or "")


def xlsx_relevant(*texts: str) -> bool:
    """제목·본문 등을 합쳐 XLSX_KEYWORDS 중 하나라도 포함하면 True."""
    blob = "\n".join(t for t in texts if t)
    return any(kw in blob for kw in XLSX_KEYWORDS)


def xlsx_to_text(data: bytes) -> str:
    return read_office(data, "document.xlsx", _document_assets_root())["text"]


def xls_to_text(data: bytes) -> str:
    return read_office(data, "document.xls", _document_assets_root())["text"]


def _office_preview_fallback(att: dict, context) -> str:
    preview_url = att.get("preview_url")

    if not preview_url:
        return ""

    try:
        text = _preview_via_browser(preview_url, context)

        # viewer에서 일부 텍스트라도 확보되면 그대로 사용한다.
        # 공주대처럼 download.do는 막혀 있지만 synapView 렌더는 허용하는
        # 사이트가 있어 preview 텍스트를 우선 신뢰한다.
        return text or ""

    except Exception as e:
        print(f"[preview fallback failed] {preview_url} -> {e}")
        return ""


def _preview_via_browser(preview_url: str, context) -> str:
    """구조 파서가 없는 레거시 첨부에만 쓰는 synapView 최후 폴백.

    synapView는 대형 HWP/HWPX를 lazy rendering 하는 경우가 많아
    단순 body 추출만으로는 앞부분 일부만 수집된다.
    따라서 viewer를 끝까지 스크롤하며 iframe 텍스트 변화를 반복 수집한다.
    """
    page = context.new_page()

    try:
        try:
            page.goto(
                preview_url,
                wait_until="domcontentloaded",
                timeout=int(os.getenv("HWP_PREVIEW_TIMEOUT_MS", "45000")),
            )
        except Exception as e:
            # synapView는 timeout 이후에도 iframe 렌더가 계속 진행되는 경우가 많다.
            # 따라서 timeout을 치명적 실패로 보지 않고 계속 스크롤 수집을 시도한다.
            print(f"[synap goto timeout ignored] {e}")

        page.wait_for_timeout(
            int(os.getenv("HWP_PREVIEW_EXTRA_WAIT_MS", "10000"))
        )

        max_scrolls = int(os.getenv("HWP_PREVIEW_MAX_SCROLLS", "1200"))
        scroll_px = int(os.getenv("HWP_PREVIEW_SCROLL_PX", "4000"))
        settle_ms = int(os.getenv("HWP_PREVIEW_SCROLL_WAIT_MS", "3500"))
        stable_limit = int(os.getenv("HWP_PREVIEW_STABLE_LIMIT", "30"))

        collected_chunks: list[str] = []
        seen_texts: set[str] = set()

        stable_count = 0
        viewer_selectors = [
            ".viewer",
            "#viewer",
            ".doc-view",
            ".synap-viewer",
            ".document-view",
            ".viewer-container",
        ]
        last_total_len = 0

        def collect_frame_texts() -> int:
            total = 0

            for frame in page.frames:
                try:
                    text = frame.inner_text("body").strip()
                except Exception:
                    continue

                if not text:
                    continue

                normalized = "\n".join(
                    line.strip()
                    for line in text.splitlines()
                    if line.strip()
                )

                if not normalized:
                    continue

                total += len(normalized)

                if normalized not in seen_texts:
                    seen_texts.add(normalized)
                    collected_chunks.append(normalized)

            return total

        # 초기 수집
        last_total_len = collect_frame_texts()

        for _ in range(max_scrolls):
            scrolled = False

            for selector in viewer_selectors:
                try:
                    locator = page.locator(selector).first

                    if locator.count() == 0:
                        continue

                    locator.evaluate(
                        "(el, y) => el.scrollBy(0, y)",
                        scroll_px,
                    )

                    scrolled = True
                    break

                except Exception:
                    continue

            # viewer container를 못 찾으면 body wheel fallback
            if not scrolled:
                try:
                    page.mouse.wheel(0, scroll_px)
                except Exception:
                    pass

            page.wait_for_timeout(settle_ms)

            current_total_len = collect_frame_texts()

            # 더 이상 텍스트 증가가 없으면 안정화 카운트 증가
            if current_total_len <= last_total_len:
                stable_count += 1
            else:
                stable_count = 0
                last_total_len = current_total_len

            # 여러 번 연속 변화 없으면 종료
            if stable_count >= stable_limit:
                break

        print(
            f"[synap collected] chunks={len(collected_chunks)} chars={sum(len(c) for c in collected_chunks)}"
        )
        merged = "\n\n".join(collected_chunks).strip()

        # 너무 긴 중복 제거
        lines = []
        seen_lines = set()

        for line in merged.splitlines():
            normalized = line.strip()

            if not normalized:
                continue

            if normalized in seen_lines:
                continue

            seen_lines.add(normalized)
            lines.append(normalized)

        return "\n".join(lines).strip()

    finally:
        try:
            page.close()
        except Exception:
            pass


def inline_image_to_text(
    image_url: str,
    context,
    document_context: str = "",
    filename: str = "notice-body-image",
) -> tuple[str, bytes | None, str | None, dict]:
    """본문 inline 이미지를 MinerU OCR·표 추출 경로로 구조화한다.

    반환: (search_text, raw_bytes, mime, analysis). 작은 UI 이미지와 로고는
    검색·렌더링 자산으로 채택하지 않는다.
    """
    try:
        data = _download(image_url, context)
    except Exception:
        return "", None, None, {"status": "download_failed"}
    if not data:
        return "", None, None, {"status": "download_failed"}

    mime_by_format = {
        "PNG": "image/png", "JPEG": "image/jpeg", "GIF": "image/gif",
        "WEBP": "image/webp", "BMP": "image/bmp",
    }
    width = height = None
    try:
        with Image.open(io.BytesIO(data)) as image:
            width, height = image.size
            mime = mime_by_format.get(str(image.format or "").upper(), "image/jpeg")
    except Exception:
        mime = "image/png" if image_url.lower().split("?", 1)[0].endswith(".png") else "image/jpeg"

    if width is not None and height is not None and (
        width < 48 or height < 32 or width * height < 4096 or max(width, height) > 20 * max(1, min(width, height))
    ):
        return "", None, None, {
            "status": "ignored_small_ui_image", "width": width, "height": height,
        }

    try:
        analysis = _analyze_image(data, mime, filename, document_context)
        if not isinstance(analysis, dict):
            raise ValueError("이미지 분석 결과 형식이 올바르지 않습니다.")
    except Exception as error:
        analysis = {
            "status": "failed", "error": f"{type(error).__name__}: {error}",
            "requiresReview": True,
        }
    analysis["width"] = width
    analysis["height"] = height
    search_text = analysis_text(analysis)
    analysis["searchText"] = search_text
    analysis["documentContext"] = document_context
    if analysis.get("kind") == "logo":
        return "", None, None, {**analysis, "status": "ignored_logo"}
    return search_text, data, mime, analysis


def attachment_to_text(
    att: dict,
    context,
    include_xlsx: bool = False,
    progress_callback: Callable[[dict], None] | None = None,
    resume_substeps: list[dict] | None = None,
    defer_notice_url: str | None = None,
    match_inline_image: Callable[[bytes], dict | None] | None = None,
):
    """att = {'filename', 'download_url', 'preview_url' | None}.

    include_xlsx: 기본 False. True면 XLSX 본문도 추출해 임베딩 대상에 포함.
                  호출자(crawler)가 xlsx_relevant(title, body)로 판정해 전달.

    반환: (text, asset_meta)
      text: '[첨부: <파일명>]\\n<본문>' (기존 호환, 실패 시 본문 자리에 사유)
      asset_meta: {
        kind: inline_image | attachment_image | attachment_pdf
              | attachment_hwpx | attachment_xlsx | attachment_other,
        filename, source_url, mime_type,
        raw_bytes: bytes | None,  — attachment_image일 때만 채워짐
        extracted_text: str
      }
    """
    # 입력 unpack
    name = att["filename"]
    ext = Path(name.lower()).suffix       # .pdf / .hwpx / .jpg ... — 소문자 통일 후 확장자 추출
    label = f"[첨부: {name}]"             # 본문 앞에 붙일 라벨 (RAG 컨텍스트에서 출처 식별용)
    source_url = att["download_url"]
    step_order = ["download", "document_structure"]
    if ext in {".hwp", ".hwpx"}:
        step_order.extend(["internal_images", "image_analysis"])
    step_labels = {
        "download": "파일 다운로드",
        "document_structure": "본문·구조 추출",
        "internal_images": "내부 이미지 추출",
        "image_analysis": "원본 이미지 보존",
    }
    steps = {key: {"key": key, "label": step_labels[key], "status": "pending"} for key in step_order}
    for saved_step in resume_substeps or []:
        key = str(saved_step.get("key") or "")
        if key in steps:
            steps[key].update(saved_step)

    def report_step(key: str, status: str, **values) -> None:
        if key not in steps:
            return
        steps[key].update({"status": status, **values})
        if progress_callback:
            progress_callback({"substeps": [dict(steps[name]) for name in step_order]})

    def structured_progress(update: dict) -> None:
        key = str(update.get("step") or "")
        status = str(update.get("status") or "processing")
        report_step(key, status, **{k: v for k, v in update.items() if k not in {"step", "status"}})

    def download_source() -> bytes:
        saved_path = str(steps["download"].get("cache_path") or "")
        if saved_path:
            path = Path(saved_path)
            if path.is_file():
                data = path.read_bytes()
                report_step("download", "complete", size=len(data), cache_path=str(path), restored=True)
                return data
        report_step("download", "processing")
        data = _download(source_url, context)
        if data:
            suffix = ext if ext and len(ext) <= 12 else ".bin"
            cache_dir = _document_assets_root() / "downloads"
            cache_dir.mkdir(parents=True, exist_ok=True)
            path = cache_dir / f"{hashlib.sha256(source_url.encode('utf-8')).hexdigest()}{suffix}"
            if not path.exists():
                path.write_bytes(data)
            report_step("download", "complete", size=len(data), cache_path=str(path))
        else:
            report_step("download", "failed")
        return data

    if not source_url:
        body = "(첨부 다운로드 URL 없음)"
        meta = {
            "kind": "attachment_other",
            "filename": name,
            "source_url": source_url,
            "mime_type": None,
            "raw_bytes": None,
            "extracted_text": body,
        }
        return f"{label}\n{body}", meta

    # 메타 기본값을 먼저 깔아두고, 아래 분기에서 필드를 덮어쓰는 패턴
    meta = {
        "kind": "attachment_other",
        "filename": name,
        "source_url": source_url,
        "mime_type": None,
        "raw_bytes": None,
        "extracted_text": "",
    }

    # try 전체로 감싸서 어떤 분기에서 예외가 나더라도 "(처리 실패: ...)" 문자열로 환원한다
    # → 호출자(crawler)는 예외 처리 없이 결과를 본문에 그대로 이어붙일 수 있다
    try:
        # ───────── 분기 1: PDF ─────────
        if ext == ".pdf":
            meta["kind"] = "attachment_pdf"
            meta["mime_type"] = "application/pdf"
            data = download_source()
            meta["raw_bytes"] = data
            report_step("document_structure", "processing")
            body, pdf_meta = extract_pdf_bytes(data, name, source_url=source_url,
                defer_notice_url=defer_notice_url,
                progress_callback=lambda progress: report_step("document_structure", "processing", **{k:v for k,v in progress.items() if k != "status"}))
            meta.update(pdf_meta)
            for key in step_order:
                report_step(key, "failed" if meta.get("review_required") else "complete")

        # ───────── Native Office: one shared LibreOffice entry for all six formats ─────────
        elif ext in {".doc", ".docx", ".ppt", ".pptx", ".xls", ".xlsx"}:
            meta["kind"] = "attachment_docx" if ext in {".doc", ".docx"} else "attachment_ppt" if ext in {".ppt", ".pptx"} else "attachment_xlsx"
            meta["mime_type"] = {
                ".doc": "application/msword",
                ".docx": "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                ".ppt": "application/vnd.ms-powerpoint",
                ".pptx": "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                ".xls": "application/vnd.ms-excel",
                ".xlsx": "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            }[ext]
            data = download_source()
            meta["raw_bytes"] = data
            report_step("document_structure", "processing")
            if defer_notice_url and ext in {".doc", ".docx", ".ppt", ".pptx"}:
                from db.document_jobs import resolve_or_queue
                structured = resolve_or_queue(data, name, source_url, defer_notice_url, _document_assets_root())
            else:
                structured = read_office(data, name, _document_assets_root())
            body = _attach_structured_figures(meta, structured)
            meta["office_engine"] = structured["engine"]
            meta["chart_contexts"] = structured.get("chart_contexts", [])
            meta["unlocated_chart_contexts"] = structured.get("unlocated_chart_contexts", [])
            if structured.get("review_required"):
                meta["review_required"] = True
                meta["review_reason"] = "office_objects_require_review"
            report_step("document_structure", "complete")

        # ───────── 분기 3: HWPX / HWP ─────────
        elif ext in (".hwpx", ".hwp"):
            meta["kind"] = "attachment_hwpx" if ext == ".hwpx" else "attachment_hwp"
            meta["mime_type"] = (
                "application/vnd.hancom.hwpx" if ext == ".hwpx" else "application/x-hwp"
            )
            file_data = download_source()
            meta["raw_bytes"] = file_data
            if not file_data:
                body = "(원본 HWP/HWPX 다운로드 실패)"
                meta["review_required"] = True
                meta["review_reason"] = "hwp_download_failed"
            else:
                report_step("document_structure", "processing")
                # Lightweight raw-text audits are validators, not a second
                # document parser. Both structured paths use the same rhwp core.
                secondary_text = _hwp5_ole_body_text(file_data) if ext == ".hwp" else _hwpx_raw_text(file_data)
                structured = extract_hwp_native(
                    file_data, name, secondary_text=secondary_text,
                    secondary_audit_reason="distribution_viewtext_not_audited" if ext == ".hwp" and secondary_text is None else None,
                    assets_root=_document_assets_root(), image_analyzer=_figure_analyzer(),
                    progress_callback=structured_progress,
                )
                derived_assets = [
                    {"kind": "attachment_hwp_structure", "filename": "document.json",
                     "storage_path": structured["structure_path"], "mime_type": "application/json",
                     "extracted_text": json.dumps(structured["quality"], ensure_ascii=False)},
                    {"kind": "attachment_hwp_markdown", "filename": "document.md",
                     "storage_path": structured["text_path"], "mime_type": "text/markdown", "extracted_text": ""},
                    *structured["binary_assets"],
                ]
                body = structured["text"]
                meta.update({
                    "storage_path": structured["original_path"], "bundle_dir": structured["bundle_dir"],
                    "text_path": structured["text_path"], "structure_path": structured["structure_path"],
                    "markdown_path": structured["text_path"],
                    "quality": structured["quality"], "document": structured["document"],
                    "review_required": structured["review_required"],
                    "review_reason": ",".join(structured["review_reasons"]) if structured["review_required"] else None,
                    "derived_assets": derived_assets, "figure_contents": structured.get("figure_contents") or [],
                    "safe_partial": not any(reason in structured["review_reasons"] for reason in
                                            ("hwp_cross_validation_below_threshold", "hwp_structure_requires_review")),
                })
                for key in step_order:
                    if steps[key]["status"] in {"pending", "processing"}:
                        report_step(key, "complete")

        # ───────── 분기 4: 이미지 첨부 ─────────
        elif ext in _IMAGE_EXTS:
            meta["kind"] = "attachment_image"
            meta["mime_type"] = "image/png" if ext == ".png" else "image/jpeg"
            data = download_source()
            meta["raw_bytes"] = data       # 멀티모달 임베딩/재처리를 위해 원본 바이트도 보존
            meta["mime_type"] = image_mime(data, meta["mime_type"])
            if match_inline_image is not None and (duplicate := match_inline_image(data)) is not None:
                meta["duplicate_of"] = duplicate
                report_step("document_structure", "complete", label="본문과 동일한 이미지")
                return "", meta
            report_step("document_structure", "processing")
            analysis = _analyze_image(data, meta["mime_type"], name)
            meta["analysis"] = analysis
            if analysis.get("document"):meta["document"]=analysis["document"]
            meta["review_required"] = bool(analysis.get("requiresReview"))
            if meta["review_required"]:
                meta["review_reason"] = analysis.get("error") or "document_region_analysis_incomplete"
            meta["derived_assets"] = analysis.get("derived_assets", [])
            meta["safe_partial"] = bool(analysis.get("safePartial"))
            meta["figure_contents"] = analysis.get("figure_contents", []) if not meta["review_required"] or meta["safe_partial"] else []
            body = analysis_text(analysis)
            if meta["review_required"] and not meta["safe_partial"]:
                meta["extracted_text"] = ""
                report_step("document_structure", "failed", error=meta["review_reason"])
                return f"{label}\n(이미지 분석 보류 — 원본 보존: {meta['review_reason']})", meta
            report_step("document_structure", "complete")

        # ───────── 분기 5: ZIP ─────────
        elif ext == ".zip":
            meta["kind"] = "attachment_zip"
            meta["mime_type"] = "application/zip"
            data = download_source()
            meta["raw_bytes"] = data
            report_step("document_structure", "processing")
            body = _zip_bytes_to_text(data, source_url, context, include_xlsx)
            if not body:
                body = "(ZIP 내부에서 처리 가능한 파일을 찾지 못했습니다.)"
            report_step("document_structure", "complete")

        # ───────── 분기 6: 그 외 확장자 ─────────
        else:
            # 모르는 포맷은 처리 시도조차 하지 않고 안내문만 남기고 early return
            body = "(지원하지 않는 확장자, 건너뜀)"
            meta["extracted_text"] = body
            return f"{label}\n{body}", meta

    except Exception as e:
        from db.document_jobs import DocumentPending
        if isinstance(e, DocumentPending):
            report_step("document_structure", "pending", job_id=e.job_id, job_state=e.state)
            raise
        # 모듈 docstring의 약속: 예외를 던지지 않고 "(처리 실패: ...)" 문자열로 회수
        body = f"(처리 실패: {e})"
        if ext in {".hwp", ".hwpx", ".doc", ".docx", ".ppt", ".pptx", ".xls", ".xlsx"}:
            meta["review_required"] = True
            meta["review_reason"] = f"structured_extraction_failed:{type(e).__name__}"
        if ext in _IMAGE_EXTS or ext == ".pdf":
            from extractors.image_analysis import DocumentAnalysisUnavailable
            blocked = isinstance(e, DocumentAnalysisUnavailable)
            meta["analysis"] = {"status": "blocked" if blocked else "failed", "requiresReview": True, "searchText": "", "error": f"{type(e).__name__}: {e}"}
            meta["review_required"] = True
            meta["review_reason"] = "document_model_unavailable" if blocked else f"image_extraction_failed:{type(e).__name__}"
            meta["extracted_text"] = ""
            for key in step_order:
                if steps[key]["status"] == "processing":
                    report_step(key, "failed", error=f"{type(e).__name__}: {e}")
            return f"{label}\n(이미지 분석 보류 — 원본 보존, MinerU OCR 설치 필요)" if blocked else f"{label}\n(이미지 분석 실패 — 원본 보존, 재검토 필요)", meta
        meta["extracted_text"] = body
        for key in step_order:
            if steps[key]["status"] == "processing":
                report_step(key, "failed", error=f"{type(e).__name__}: {e}")
        return f"{label}\n{body}", meta

    # 정상 분기(PDF / 엑셀 / HWPX 성공 / 이미지)의 공통 마무리:
    #   본문이 비어있어도 라벨 + 안내문은 보장해서 호출자가 항상 "라벨\n본문" 형태를 받게 한다
    text = f"{label}\n{body}" if body else f"{label}\n(추출 텍스트 없음)"
    if not body and meta.get("review_required"):
        text = f"{label}\n(분석 보류 — 원본 보존: {meta.get('review_reason') or '재검토 필요'})"
    meta["extracted_text"] = body
    from extractors.source_document import document_from_meta
    meta["document"] = document_from_meta(meta)
    if meta.get("raw_bytes") is not None and ext in {".pdf", ".doc", ".docx", ".hwp", ".hwpx", ".ppt", ".pptx"}:
        from extractors.attachment_pages import source_document_locations
        meta["document"] = source_document_locations(meta["raw_bytes"], name, meta["document"])
    return text, meta


def extract_attachment_text(path: str | Path) -> str:
    """파일 경로 기반 generic attachment text extractor.

    curriculum/document crawler 등에서 공통 사용.
    """
    file_path = Path(path)
    ext = file_path.suffix.lower()
    data = file_path.read_bytes()

    if ext == ".pdf":
        return _pdf_bytes_full(data)

    if ext in {".doc", ".docx", ".ppt", ".pptx", ".xls", ".xlsx"}:
        return read_office(data, file_path.name, _document_assets_root())["text"]

    if ext == ".hwpx":
        return hwpx_bytes_to_text(data)

    if ext == ".hwp":
        return hwp_bytes_to_text(data, file_path.name)

    if ext in _IMAGE_EXTS:
        mime = "image/png" if ext == ".png" else "image/jpeg"
        return _analyze_image_text(data, mime, file_path.name)

    raise ValueError(f"지원하지 않는 attachment 확장자: {ext}")
