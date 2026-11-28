"""Isolated LibreOffice headless rendering; no HWP conversion or XML rewriting.

The renderer loads an Office document as a whole. Rasterization and inference
are separate, page-at-a-time stages. Resource limits fail explicitly, rather
than pretending that PDF PageRange makes the Office loader stream its input.
"""
from __future__ import annotations

import hashlib
from pathlib import Path
import tempfile

import pymupdf

FORMATS = {".ppt", ".pptx", ".doc", ".docx", ".xls", ".xlsx"}


def check_visible_cjk(pdf):
    """Catch the observed headless export bug: native Korean but empty pixels.

    This is a narrow pixel integrity check, not a document-quality score or
    layout classifier. Inspect a small glyph sample on each Korean text page.
    """
    from PIL import Image
    checked = 0
    for page in pdf:
        characters = [char for block in page.get_text("rawdict")["blocks"] for line in block.get("lines", [])
                      for span in line["spans"] for char in span["chars"]
                      if 0xAC00 <= ord(char["c"]) <= 0xD7AF or 0x3400 <= ord(char["c"]) <= 0x9FFF or 0x3040 <= ord(char["c"]) <= 0x30FF]
        if len(characters) < 3:
            continue
        checked += 1
        pixels = page.get_pixmap(matrix=pymupdf.Matrix(1.5, 1.5), alpha=False)
        image = Image.frombytes("RGB", (pixels.width, pixels.height), pixels.samples).convert("L")
        visible = 0
        for char in characters[:12]:
            box = pymupdf.Rect(char["bbox"]) * pymupdf.Matrix(1.5, 1.5)
            crop = image.crop(tuple(map(int, (box.x0, box.y0, box.x1, box.y1))))
            if crop.width and crop.height and crop.getextrema()[1] - crop.getextrema()[0] > 16:
                visible += 1
        if not visible:
            raise RuntimeError(f"Office 변환 화면 {page.number+1}에서 CJK 글리프가 보이지 않습니다. LibreOffice·글꼴 환경을 확인하세요. 이 화면을 VLM에 보내지 않습니다.")
    return checked


from office_engine.runtime import executable


def _legacy_slide_count(source):
    from office_engine.runtime import run
    with tempfile.TemporaryDirectory(prefix="knu-slide-count-") as temporary:
        native=run(source,temporary,export_pdf=False)
        return len(native["slides"])


def render_office(data,filename,assets_root,**kwargs):
    return _render_office(data,filename,assets_root,**kwargs)


def rendered_metadata(result):
    folder=Path(result["folder"]);target=folder/"view.pdf"
    with pymupdf.open(target) as pdf:
        count=len(pdf);checked=check_visible_cjk(pdf)
    metrics=result["native"].get("metrics",{})
    return {"source_sha256":result["source_sha256"],"view_sha256":hashlib.sha256(target.read_bytes()).hexdigest(),
        "renderer":result["engine"],"storage_path":str(target),"unit_count":count,
        "elapsed_seconds":metrics.get("seconds",0),"peak_rss_mb":metrics.get("peak_rss_mib",0),
        "checkpoint_reused":result.get("checkpoint_reused",False),"cjk_pixel_check_pages":checked}


def _render_office(data,filename,assets_root,*,use_cache=True,timeout=None,memory_mb=None,progress_callback=None):
    from office_engine import extract
    if Path(filename).suffix.lower() not in FORMATS:raise ValueError('화면 변환은 PPT/PPTX/DOC/DOCX만 지원합니다.')
    result=extract(data,filename,assets_root,render=True,use_cache=use_cache,timeout=timeout,memory_mb=memory_mb)
    rendered=rendered_metadata(result)
    if progress_callback:progress_callback({"phase":"rendered","elapsed_seconds":rendered["elapsed_seconds"],"peak_rss_mb":rendered["peak_rss_mb"]})
    return rendered


def attach_view(result, rendered, filename):
    document = result["document"]
    document.update(view_sha256=rendered["view_sha256"], renderer=rendered["renderer"],
                    rendering_metrics={k: rendered[k] for k in ("elapsed_seconds", "peak_rss_mb", "unit_count")})
    if Path(filename).suffix.lower() in {".doc", ".docx", ".xls", ".xlsx"}:
        document["page_basis"] = "libreoffice_layout"
    result["derived_assets"].append({"kind": "attachment_rendered_pdf", "filename": "rendered-view.pdf",
        "storage_path": rendered["storage_path"], "mime_type": "application/pdf", "sha256": rendered["view_sha256"],
        "source_sha256": rendered["source_sha256"], "renderer": rendered["renderer"]})
    result["engine"] = rendered["renderer"]
    return result
