import io
from pathlib import Path

import pytest
from PIL import Image

import extractors.hwp_structured as hwp
from extractors.hwp_structured import (
    _figure_appendix,
    _figure_search_contents,
    _insert_figure_descriptions,
    _number_figure_placements,
)


def test_bindata_hex_id_keeps_the_actual_picture_and_context(tmp_path, monkeypatch):
    streams = {}
    for name, color in [("BIN000A.bmp", "red"), ("BIN002B.bmp", "green"), ("BIN0043.bmp", "blue")]:
        output = io.BytesIO()
        Image.new("RGB", (180, 100), color).save(output, "BMP")
        streams[name] = output.getvalue()

    class OleFixture:
        def __enter__(self): return self
        def __exit__(self, *_): pass
        def listdir(self): return [["BinData", name] for name in streams]
        def openstream(self, name): return io.BytesIO(streams[name.split("/")[-1]])

    monkeypatch.setattr(hwp.olefile, "OleFileIO", lambda _: OleFixture())
    figures = {number: {"number": number, "label": f"그림 {number}", "blockIndex": number,
                        "context": context, "matchMethod": "hwp_picture_record_bin_item_id", "matchConfidence": 1.0}
               for number, context in [(10, "로고"), (43, "은행나무"), (67, "총장 인물 사진")]}
    calls = []
    def analyze(binary, mime, filename, context):
        calls.append((filename, context))
        return {"status": "complete", "description": context}

    assets, _ = hwp._extract_binaries(b"fixture", tmp_path, analyze, "", figures)

    assert [a["binaryId"] for a in assets] == [10, 43, 67]
    assert calls == [("BIN000A.bmp", "로고"), ("BIN002B.bmp", "은행나무"), ("BIN0043.bmp", "총장 인물 사진")]
    assert assets[-1]["figure"]["number"] == 67
    assert figures[67]["analysis"]["description"] == "총장 인물 사진"
    # A changed reference must not change source pixels or manager previews.
    assert Path(assets[-1]["storage_path"]).read_bytes() == streams["BIN0043.bmp"]


@pytest.mark.parametrize("name,expected", [
    ("BinData/BIN0001.bmp", 1),
    ("BinData/BIN000A.bmp", 10),
    ("BIN0010.png", 16),
    ("BIN0043.jpg", 67),
    ("bin00af.bmp", 175),
    ("BINFFFF.ole", 65535),
    ("BIN0000.bmp", None),
    ("BIN0043extra.bmp", None),
    ("BIN00G1.bmp", None),
    ("BIN004.bmp", None),
    ("BIN00043.bmp", None),
    ("picture.bmp", None),
])
def test_bindata_ids_are_full_hexadecimal_names_not_decimal_prefixes(name, expected):
    assert hwp._bindata_id(name) == expected


def test_hwp_figures_keep_picture_record_id_and_surrounding_context():
    blocks = [
        {"type": "paragraph", "text": "학문기초교양 과목을 필터링한다."},
        {
            "type": "table",
            "rows": 1,
            "columns": 1,
            "cells": [{"row": 0, "column": 0, "rowSpan": 1, "columnSpan": 1, "text": "[그림]"}],
        },
        {"type": "paragraph", "text": "본인이 선택하여 3학점 이수한다."},
        {
            "type": "table",
            "rows": 1,
            "columns": 2,
            "cells": [
                {"row": 0, "column": 0, "rowSpan": 1, "columnSpan": 1, "text": "일반교양"},
                {"row": 0, "column": 1, "rowSpan": 1, "columnSpan": 1, "text": "필터링 [그림]"},
            ],
        },
    ]

    figures = _number_figure_placements(blocks, [4, 2])

    assert blocks[1]["cells"][0]["text"] == "[그림 1]"
    assert blocks[3]["cells"][1]["text"] == "필터링 [그림 2]"
    assert figures[0]["binaryId"] == 4
    assert "학문기초교양" in figures[0]["context"]
    assert "3학점" in figures[0]["context"]
    assert figures[1]["binaryId"] == 2
    assert "일반교양 | 필터링 [그림]" in figures[1]["context"]
    assert figures[1]["matchMethod"] == "hwp_picture_record_bin_item_id"


def test_figure_appendix_only_uses_reviewed_search_text():
    figures = [
        {"number": 1, "context": "학문기초교양 필터", "analysis": {"searchText": "엑셀 필터 화면"}},
        {"number": 2, "context": "다른 문맥", "analysis": {"searchText": "불확실", "requiresReview": True}},
    ]

    appendix = _figure_appendix(figures)

    assert "[그림 1]" in appendix
    assert "엑셀 필터 화면" in appendix
    assert "[그림 2]" not in appendix
    contents = _figure_search_contents(figures)
    assert len(contents) == 1
    assert contents[0]["text"].startswith("[그림 1]\n")


def test_figure_description_is_inserted_at_original_marker_not_document_end():
    figures = [{
        "number": 1,
        "analysis": {
            "description": "학문기초교양만 선택하는 엑셀 필터 예시다.",
            "ocrText": "2017~2020학년도 학문기초교양",
        },
    }]
    source = "위 문장\n\n| [그림 1] |\n| --- |\n\n아래 문장"

    rendered = _insert_figure_descriptions(source, figures, markdown=True)

    assert "[그림 1]<br>[그림 설명]" in rendered
    assert "[그림 내 텍스트] 2017~2020" in rendered
    assert rendered.index("학문기초교양만") < rendered.index("아래 문장")


def test_unreviewed_figure_description_is_not_inserted():
    source = "본문 [그림 1] 뒤 문장"
    figures = [{
        "number": 1,
        "analysis": {"description": "불확실한 설명", "requiresReview": True},
    }]

    assert _insert_figure_descriptions(source, figures, markdown=False) == source


@pytest.mark.parametrize("analysis,review", [
    ({"status": "failed", "error": "ImageOutputTruncated"}, True),
    ({"status": "partial", "requiresReview": True}, True),
    ({"status": "blocked", "requiresReview": True}, True),
    ({"status": "complete", "description": "정상 그림 설명"}, False),
    ({}, False),  # tiny icon deliberately preserved without analysis
])
def test_hwp_text_cross_validation_cannot_hide_failed_picture(monkeypatch, tmp_path, analysis, review):
    monkeypatch.setattr(hwp, "read_document", lambda *_: {
        "blocks": [{"type":"paragraph","text":"정상 본문","source":{}},
                   {"type":"image_reference","binaryId":1,"source":{}}], "binaries":[]})
    monkeypatch.setattr(hwp, "_extract_binaries", lambda *_: (
        [{"filename":"BIN0001.png","binaryId":1,"analysis":analysis,
          "storage_path":"fixture.png","mime_type":"image/png","sha256":"a"*64,"width":100,"height":100}],
        {"binaryExtractionRatio":1.0}))
    result = hwp.extract_hwp_structured(b"fixture", "test.hwp", secondary_text="정상 본문", assets_root=tmp_path)
    assert result["quality"]["score"] == 1.0
    assert result["review_required"] is review
    assert result["quality"]["status"] == ("review_required" if review else "accepted")
    assert result["review_reasons"] == (["image_analysis_requires_review"] if review else [])
    assert Path(result["original_path"]).read_bytes() == b"fixture"
