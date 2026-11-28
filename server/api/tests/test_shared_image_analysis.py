"""Source images and MinerU transcription retained by the current document pipeline."""

import hashlib
import io

import pytest
from PIL import Image

from api import document_model
from extractors import image_analysis, pdf_document


def image_bytes(format="PNG"):
    output = io.BytesIO()
    Image.new("RGB", (300, 200), "white").save(output, format)
    return output.getvalue()


def test_embedded_figure_preserves_pixels_without_loading_ocr(monkeypatch):
    def unexpected(*_args, **_kwargs):
        pytest.fail("A figure is preserved for the answer model.")

    monkeypatch.setattr(document_model, "extract", unexpected)
    raw = image_bytes()
    result = image_analysis.analyze_image(raw, "image/png", scope="figure")
    assert result["sourceDigest"] == hashlib.sha256(raw).hexdigest()
    assert result["engine"] == "source_image"
    assert result["searchText"] == result["ocrText"] == ""


def test_disabled_page_recognition_retains_original_and_dimensions(monkeypatch, tmp_path):
    monkeypatch.setattr(document_model, "enabled", lambda: False)
    monkeypatch.setenv("DOCUMENT_ASSETS_ROOT", str(tmp_path))
    raw = image_bytes()
    result = image_analysis.analyze_image(raw, "image/png", "source.png")
    assert result["skipReason"] == "ocr_disabled"
    assert result["searchText"] == ""
    assert result["document"]["page_count"] == 1
    with Image.open(result["sourceImage"]) as saved:
        assert saved.size == (300, 200)
        assert saved.getpixel((0, 0)) == (255, 255, 255)


def test_page_recognition_keeps_literal_text_and_original_figure(monkeypatch, tmp_path):
    text = 'List<T> value = parse("<script>");'
    monkeypatch.setattr(document_model, "enabled", lambda: True)
    monkeypatch.setattr(document_model, "extract", lambda *_args, **_kwargs: {"blocks": [
        {"type": "text", "content": text, "bbox": [0, 0, .9, .2]},
        {"type": "image", "bbox": [.2, .3, .8, .9]},
    ]})
    monkeypatch.setenv("DOCUMENT_ASSETS_ROOT", str(tmp_path))
    result = image_analysis.analyze_image(image_bytes(), "image/png", "source.png")
    assert result["searchText"] == text
    assert [block["kind"] for block in result["blocks"]] == ["text", "figure"]
    with Image.open(result["derived_assets"][0]["storage_path"]) as crop:
        assert crop.size == (180, 120)


def test_pdf_figure_is_saved_with_crop_provenance(tmp_path):
    block, figure, asset = pdf_document._figure(
        image_bytes(), {"id": "r1", "bboxPixels": [0, 0, 120, 60],
                        "bboxNormalized": [0, 0, .4, .3]},
        2, 1, "Source context", tmp_path,
    )
    assert block["image"]["sha256"] == asset["sha256"]
    assert figure["pageNumber"] == 2 and figure["context"] == "Source context"
    with Image.open(asset["storage_path"]) as crop:
        assert crop.size == (120, 60)
    assert asset["analysis"]["engine"] == "source_image"


def test_mime_is_detected_from_bytes():
    assert image_analysis.image_mime(image_bytes("WEBP"), "image/jpeg") == "image/webp"


def test_review_only_text_is_not_indexed():
    assert image_analysis.analysis_text({"requiresReview": True, "searchText": "uncertain"}) == ""
    assert image_analysis.analysis_text({"requiresReview": True, "safePartial": True,
                                         "searchText": "verified source"}) == "verified source"


def test_retired_recognition_scope_is_rejected():
    with pytest.raises(ValueError, match="Unknown image scope"):
        image_analysis.analyze_image(image_bytes(), "image/png", scope="ocr_table")
