import io

from PIL import Image
import pytest

import extractors.attachments as attachments
from model import ImageOutputTruncated, ImageAnalysisTimeout




def test_tiny_inline_ui_image_is_ignored_before_vlm(monkeypatch):
    output = io.BytesIO()
    Image.new("RGB", (24, 24), "white").save(output, "PNG")
    monkeypatch.setattr(attachments, "_download", lambda url, context: output.getvalue())
    monkeypatch.setattr(
        attachments,
        "_analyze_image",
        lambda *args, **kwargs: (_ for _ in ()).throw(AssertionError("tiny image must not call VLM")),
    )

    text, raw, mime, analysis = attachments.inline_image_to_text(
        "https://example.test/icon.png", object(), "공지 문맥", "[본문 그림 1]",
    )

    assert text == ""
    assert raw is None
    assert mime is None
    assert analysis["status"] == "ignored_small_ui_image"


def image_bytes():
    output = io.BytesIO()
    Image.new("RGB", (300, 200), "white").save(output, "PNG")
    return output.getvalue()


@pytest.mark.parametrize("error", [ImageOutputTruncated("token limit"), ImageAnalysisTimeout("deadline")])
def test_failed_inline_analysis_preserves_original_without_search_text(monkeypatch, error):
    data = image_bytes()
    monkeypatch.setattr(attachments, "_download", lambda *args, **_wire: data)

    def fail(*args, **_wire):
        raise error

    monkeypatch.setattr(attachments, "_analyze_image", fail)
    text, raw, mime, analysis = attachments.inline_image_to_text("https://example.test/poster.png", object())
    assert text == analysis["searchText"] == ""
    assert raw == data
    assert mime == "image/png"
    assert analysis["status"] == "failed"
    assert analysis["requiresReview"] is True


@pytest.mark.parametrize("raw", ['{"ocrText":"partial', "not JSON", "{}", '{"ocrText":[],"description":"bad"}'])
def test_broken_analysis_is_not_indexed_as_description(monkeypatch, raw):
    data = image_bytes()
    monkeypatch.setattr(attachments, "_download", lambda *args, **_wire: data)
    monkeypatch.setattr(attachments, "_analyze_image", lambda *args, **_wire: raw)
    text, original, _, analysis = attachments.inline_image_to_text("https://example.test/poster.png", object())
    assert text == ""
    assert original == data
    assert analysis["status"] == "failed"




def test_failed_attachment_image_keeps_original_for_review(monkeypatch):
    data = image_bytes()
    monkeypatch.setattr(attachments, "_download", lambda *args, **_wire: data)

    def fail(*args, **_wire):
        raise ImageOutputTruncated("token limit")

    monkeypatch.setattr(attachments, "_analyze_image", fail)
    text, meta = attachments.attachment_to_text({
        "filename": "calendar.png", "download_url": "https://example.test/calendar.png",
    }, object())
    assert meta["raw_bytes"] == data
    assert meta["extracted_text"] == ""
    assert meta["review_required"] is True
    assert "원본 보존" in text
