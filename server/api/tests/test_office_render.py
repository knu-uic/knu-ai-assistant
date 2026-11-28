import io
from pathlib import Path

import pymupdf
import pytest
from pptx import Presentation
from pptx.util import Inches

from extractors import office_render
from extractors.source_document import source_units
from extractors.attachment_pages import render_pages


@pytest.fixture
def deck():
    presentation = Presentation()
    for index in range(1, 4):
        slide = presentation.slides.add_slide(presentation.slide_layouts[6])
        slide.shapes.add_textbox(Inches(1), Inches(1), Inches(4), Inches(1)).text = f"UNIT-{index}"
        if index == 2:
            slide._element.set("show", "0")
    output = io.BytesIO()
    presentation.save(output)
    return output.getvalue()


@pytest.fixture
def renderer():
    try:
        return office_render.executable()
    except RuntimeError:
        pytest.skip("LibreOffice integration runtime not installed")


def test_real_render_keeps_hidden_slide_and_validates_cached_bytes(renderer, deck, tmp_path):
    result = office_render.render_office(deck, "notice.pptx", tmp_path, use_cache=False)
    with pymupdf.open(result["storage_path"]) as pdf:
        assert len(pdf) == 3
        assert [f"UNIT-{i+1}" in p.get_text() for i, p in enumerate(pdf)] == [True] * 3
    assert result["peak_rss_mb"] > 0 and not result["checkpoint_reused"]
    assert office_render.render_office(deck, "notice.pptx", tmp_path)["checkpoint_reused"]
    Path(result["storage_path"]).write_bytes(b"corrupt cache")
    refreshed = office_render.render_office(deck, "notice.pptx", tmp_path)
    assert not refreshed["checkpoint_reused"] and refreshed["unit_count"] == 3


def test_renderer_resource_failures_do_not_publish_a_partial_pdf(renderer, deck, tmp_path):
    with pytest.raises(MemoryError):
        office_render.render_office(deck, "notice.pptx", tmp_path, memory_mb=1, use_cache=False)
    assert not list(tmp_path.rglob("view.pdf"))
    with pytest.raises(TimeoutError):
        office_render.render_office(deck, "notice.pptx", tmp_path, timeout=.01, use_cache=False)
    assert not list(tmp_path.rglob("view.pdf"))


@pytest.mark.parametrize("filename", ["notice.hwp", "notice.hwpx", "notice.xlsx"])
def test_visual_renderer_does_not_convert_hwp_or_excel(filename, tmp_path):
    with pytest.raises(ValueError):
        office_render.render_office(b"original", filename, tmp_path)




def test_missing_korean_pixels_are_rejected_before_vlm():
    with pymupdf.open() as pdf:
        page = pdf.new_page()
        page.insert_text((30, 50), "한글이 사라짐", fontname="korea", render_mode=3)
        with pytest.raises(RuntimeError, match="글리프"):
            office_render.check_visible_cjk(pdf)
    with pymupdf.open() as pdf:
        page = pdf.new_page()
        page.insert_text((30, 50), "한글이 보임", fontname="korea")
        assert office_render.check_visible_cjk(pdf) == 1
