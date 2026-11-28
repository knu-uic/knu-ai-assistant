"""Short-lived native reader, shared by HWP and HWPX. No wrapper/conversion."""
from __future__ import annotations

import json
import os
from pathlib import Path
import re
import subprocess
import tempfile

from process_lock import exclusive_file_lock

BUILD = Path(__file__).resolve().parents[1] / "third_party/rhwp/build"
REVISION = "03351190ec35436e58cbfee0aa9278a8fdc04a59"
PAGE_HEADER = re.compile(r"^=== 페이지 \d+ \(global_idx=(\d+), section=(\d+),")
PAGE_ITEM = re.compile(r"^\s+(?:FullParagraph|PartialParagraph|Table|PartialTable|Shape)\s+pi=(\d+)\b")


def reader_binary():
    binary = BUILD / ("knu-hwp-reader.exe" if os.name == "nt" else "knu-hwp-reader")
    if not binary.is_file():
        raise RuntimeError("rhwp 실행 도구가 준비되지 않았습니다. npm run setup:dev를 실행하세요.")
    return binary


def _run(arguments):
    # All workers on this host share the lock, limiting native layout RAM peaks.
    lock = Path(tempfile.gettempdir()) / f"knu-rhwp-{getattr(os, 'getuid', lambda: 'user')()}.lock"
    with exclusive_file_lock(lock):
        completed = subprocess.run([str(reader_binary()), *map(str, arguments)],
                                   capture_output=True, encoding="utf-8", timeout=180, check=False)
    if completed.returncode:
        raise RuntimeError("rhwp 원본 읽기 실패: " + completed.stderr[-1600:])
    return completed.stdout


def _page_locations(value: str):
    mapping = {}
    page = section = None
    for line in value.splitlines():
        header = PAGE_HEADER.match(line)
        if header:
            page, section = int(header[1]) + 1, int(header[2])
        elif page is not None and (item := PAGE_ITEM.match(line)):
            mapping.setdefault((section, int(item[1])), set()).add(page)
    return mapping


def read_document(data: bytes, filename: str, output: Path, *, paginate=True, resolve_chart_data=True) -> dict:
    if Path(filename).suffix.lower() not in {".hwp", ".hwpx"}:
        raise ValueError("HWP/HWPX 전용 추출기입니다.")
    output.mkdir(parents=True, exist_ok=True)
    # Temporary input is always the original byte sequence; no format changes.
    with tempfile.TemporaryDirectory(prefix="knu-rhwp-") as temporary:
        source = Path(temporary) / ("source" + Path(filename).suffix.lower())
        source.write_bytes(data)
        _run(["extract" if paginate else "text", source, output])
    result = json.loads((output / "structure.json").read_text(encoding="utf-8"))
    if result.get("schema_version") != 1 or result.get("revision") != REVISION:
        raise ValueError("rhwp 실행 도구 버전이 현재 연결 코드와 일치하지 않습니다.")
    for binary in result.get("binaries") or []:
        path = (output / binary["path"]).resolve()
        if output.resolve() not in path.parents or not path.is_file():
            raise ValueError("잘못된 rhwp 바이너리 경로")
        binary["storage_path"] = str(path)
    if resolve_chart_data:
        from extractors.hwp_charts import resolve_charts
        resolve_charts(result, walk_blocks)
    mapping = _page_locations((output / "page-items.txt").read_text(encoding="utf-8")) if paginate else {}
    page_info = {key: {"page_numbers": sorted(pages), "page_start": min(pages), "page_end": max(pages),
                      "page_location_precision": "host_paragraph_range"} for key, pages in mapping.items()}
    unknown = {"page_numbers": [], "page_start": None, "page_end": None, "page_location_precision": "unmapped"}
    # Cell/control path components recur in tens of thousands of source spans.
    # Share immutable dictionaries/lists instead of allocating copies per block.
    components, paths = {}, {}

    def locate(blocks):
        for block in blocks:
            location = block.setdefault("source", {})
            path = []
            for component in location.get("path") or []:
                key = tuple(sorted(component.items()))
                path.append(components.setdefault(key, component))
            key = tuple(tuple(sorted(component.items())) for component in path)
            location["path"] = paths.setdefault(key, path)
            info = page_info.get((location.get("section_index"), location.get("paragraph_index")), unknown)
            # Header/footer/note positioning follows a different layout scope;
            # a host anchor's page must not be presented as their actual page.
            if any(p.get("kind") in {"header", "footer", "footnote", "endnote", "hidden_comment"}
                   for p in location.get("path") or []):
                info = unknown
            location.update(info)
            for cell in block.get("cells") or []:
                locate(cell.get("blocks") or [])
    locate(result.get("blocks") or [])
    return result


def walk_blocks(blocks):
    for block in blocks:
        yield block
        for cell in block.get("cells") or []:
            yield from walk_blocks(cell.get("blocks") or [])


def original_text(blocks):
    return "\n".join(str(block.get("text") or "") for block in walk_blocks(blocks)
                     if block.get("type") in {"paragraph", "equation"})


def read_text(data: bytes, filename: str):
    with tempfile.TemporaryDirectory(prefix="knu-rhwp-text-") as temporary:
        result = read_document(data, filename, Path(temporary), paginate=False, resolve_chart_data=False)
        return original_text(result["blocks"])


def query_pages(data: bytes, filename: str, start: int, end: int, *, images=False):
    with tempfile.TemporaryDirectory(prefix="knu-rhwp-pages-") as temporary:
        source = Path(temporary) / ("source" + Path(filename).suffix.lower())
        source.write_bytes(data)
        result=json.loads(_run(["page-images" if images else "pages",source,start,end]))
        if images:
            import pymupdf
            for page in result['pages']:
                svg=page.pop('svg')
                with pymupdf.open(stream=svg.encode(),filetype='svg') as rendered:
                    sheet=rendered[0];scale=min(2,2048/max(sheet.rect.width,sheet.rect.height))
                    page['image']=sheet.get_pixmap(matrix=pymupdf.Matrix(scale,scale),alpha=False).tobytes('png')
        return result
