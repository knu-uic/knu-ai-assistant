import io
import json
from pathlib import Path

import pymupdf
import pytest
from PIL import Image

from api.figures import figure_evidence, render_figure_tokens, related_figures


def pixels(size=(600, 800)):
    out = io.BytesIO()
    Image.new("RGB", size, "white").save(out, "PNG")
    return out.getvalue()


def response(*args):
    return json.dumps({"kind": "photo", "ocrText": "", "description": "빨간 원으로 표시된 승차 위치", "contextMatch": "supports"})


























def test_only_current_retrieved_figure_can_be_attached():
    allowed = {}
    raw = {"related_images": [{"asset_id": 42, "description": "실제 승차 위치", "url": "https://bad.test"}]}
    evidence = figure_evidence(raw, allowed)
    assert "url" not in evidence["related_images"][0]
    assert raw["related_images"][0]["url"] == "https://bad.test"
    answer = render_figure_tokens("[그림:42] [그림:999] ![임의 그림](/api/notice-assets/10/content)", allowed)
    assert "![실제 승차 위치](/api/notice-assets/42/content)" in answer
    assert "999" not in answer and "/10/" not in answer


def test_document_markers_do_not_collide_across_attachments():
    figures = [{"asset_id": 1, "number": 1, "marker": "[그림 1 · aaa]"},
               {"asset_id": 2, "number": 1, "marker": "[그림 1 · bbb]"}]
    assert [v["asset_id"] for v in related_figures(figures, "정류장 [그림 1 · bbb]")] == [2]
