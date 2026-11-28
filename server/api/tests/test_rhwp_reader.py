import hashlib
import io
from pathlib import Path

from PIL import Image
import pytest

import extractors.hwp_structured as hwp
from extractors.rhwp_reader import _page_locations, read_document, REVISION
from extractors.source_document import source_units
from embedding.embed import prepare_document_chunks
from extractors.attachment_pages import read_pages, source_document_locations


def location(path=()):
    return {"section_index": 2, "paragraph_index": 8, "path": list(path),
            "page_start": 2, "page_end": 3, "page_numbers": [2, 3],
            "page_location_precision": "host_paragraph_range"}


def test_native_record_ids_override_storage_names_and_external_references_are_not_images(tmp_path, monkeypatch):
    image = io.BytesIO()
    Image.new("RGB", (180, 100), "red").save(image, "PNG")
    binary = tmp_path / "BIN000C.png"
    binary.write_bytes(image.getvalue())
    monkeypatch.setattr(hwp, "read_document", lambda *_: {
        "blocks": [{"type": "image_reference", "binaryId": 1, "source": location()},
                   {"type": "image_reference", "binaryId": 2, "source": location()}],
        "binaries": [{"filename": binary.name, "storage_path": str(binary), "binaryId": 1, "storageId": 12}],
        "external_references": [{"binaryId": 2, "absolute_path": "D:\\original\\photo.jpg", "relative_path": ""}]})
    calls = []
    result = hwp.extract_hwp_structured(b"original", "test.hwp", assets_root=tmp_path / "assets",
                                       image_analyzer=lambda *args: calls.append(args) or {"description": "실제 그림"})
    assert len(calls) == 1 and calls[0][0] == image.getvalue()
    structure = __import__("json").loads(Path(result["structure_path"]).read_text())
    assert structure["figures"][0]["filename"] == "BIN000C.png"
    assert structure["figures"][1]["analysis"]["reviewReason"] == "external_image_not_embedded"
    assert structure["figures"][1]["externalReference"]["binaryId"] == 2


@pytest.mark.parametrize("suffix,content,skipped", [
    ("ai", b"%!PS-Adobe-3.0\nvector", True),
    ("wmf", b"\xd7\xcd\xc6\x9a" + b"\0" * 40, True),
    ("wmf", b"\x01\x00\x09\x00\x00\x03" + b"\0" * 40, True),
    ("emf", b"\x01\x00\x00\x00" + b"\0" * 36 + b" EMF", True),
    ("svg", b'<svg xmlns="http://www.w3.org/2000/svg"/>', True),
    ("bin", b"unrecognized image", False),
])
def test_vectors_are_preserved_without_model_calls_or_false_review_flags(tmp_path, monkeypatch, suffix, content, skipped):
    binary = tmp_path / f"BIN0001.{suffix}"
    binary.write_bytes(content)
    monkeypatch.setattr(hwp, "read_document", lambda *_: {
        "blocks": [{"type": "paragraph", "text": "앞", "source": location()},
                   {"type": "image_reference", "binaryId": 1, "source": location()},
                   {"type": "paragraph", "text": "뒤", "source": location()}],
        "binaries": [{"filename": binary.name, "storage_path": str(binary), "binaryId": 1}]})
    calls = []
    result = hwp.extract_hwp_structured(b"source", "test.hwp", assets_root=tmp_path / "assets",
                                       image_analyzer=lambda *args: calls.append(args) or {})
    assert not calls
    assert Path(result["binary_assets"][0]["storage_path"]).read_bytes() == content
    before, figure, after = result["document"]["blocks"]
    assert (before["text"], figure["kind"], after["text"]) == ("앞", "figure", "뒤")
    assert figure["image"]["binary_id"] == 1
    assert result["quality"]["vectorSkippedReferenceCount"] == int(skipped)
    assert result["quality"]["imageReviewCount"] == int(not skipped)
    if skipped:
        assert result["binary_assets"][0]["analysis"] == {"status": "skipped", "skipReason": "vector_analysis_disabled"}


@pytest.mark.parametrize("extension", ["hwp", "hwpx"])
def test_one_backend_keeps_nested_table_picture_original_and_description_order(tmp_path, monkeypatch, extension):
    image = io.BytesIO()
    Image.new("RGB", (180, 100), "red").save(image, "PNG")
    pixels = image.getvalue()
    binary = tmp_path / "BIN000A.png"
    binary.write_bytes(pixels)
    cell = location([{"kind": "control", "index": 0}, {"kind": "cell", "index": 0},
                     {"kind": "paragraph", "index": 0}, {"kind": "group", "index": 1}])
    blocks = [{"type": "paragraph", "text": "앞 문단", "source": location()},
              {"type": "table", "rows": 1, "columns": 1, "source": location(), "cells": [
                  {"row": 0, "column": 0, "rowSpan": 1, "columnSpan": 1, "blocks": [
                      {"type": "paragraph", "text": "셀 앞", "source": cell},
                      {"type": "image_reference", "binaryId": 10, "source": cell},
                      {"type": "paragraph", "text": "셀 뒤", "source": cell}]}]},
              {"type": "paragraph", "text": "뒤 문단", "source": location()}]
    backend_calls, model_calls = [], []

    def reader(data, filename, output):
        backend_calls.append((data, filename))
        return {"blocks": blocks, "binaries": [{"filename": binary.name, "storage_path": str(binary)}],
                "page_count": 3, "page_basis": "rhwp_layout", "core_version": "0.7.17"}

    def analyze(data, mime, filename, context):
        model_calls.append((data, context))
        return {"status": "complete", "description": "화살표는 다음 단계를 가리킴", "ocrText": "사진 원문"}

    monkeypatch.setattr(hwp, "read_document", reader)
    name = f"안내.{extension}"
    result = hwp.extract_hwp_structured(b"original", name, assets_root=tmp_path / "assets",
                                       image_analyzer=analyze, secondary_text="앞 문단 셀 앞 셀 뒤 뒤 문단")
    text = result["markdown"]
    before, table, after = result["document"]["blocks"]
    assert before["text"] == "앞 문단" and after["text"] == "뒤 문단"
    children = table["table"]["cells"][0]["blocks"]
    assert [block["kind"] for block in children] == ["text", "figure", "text"]
    assert [children[0]["text"], children[-1]["text"]] == ["셀 앞", "셀 뒤"]
    assert children[1]["image"]["binary_id"] == 10
    assert "화살표는 다음 단계를 가리킴" not in text
    assert model_calls[0][0] == pixels and "셀 앞" in model_calls[0][1] and "셀 뒤" in model_calls[0][1]
    assert backend_calls == [(b"original", name)]
    assert Path(result["original_path"]).read_bytes() == b"original"
    document = source_document_locations(b"original", name, result["document"])
    assert document["page_basis"] == "rhwp_layout" and document["pagination_status"] == "computed_unverified"
    assert document["text"] == text
    assert next(source_units(document))[1]["spans"][0]["source_location"]["section_index"] == 2
    chunks = prepare_document_chunks("공지", "본문", [{"name": name, "text": text, "document": document}],
                                     chunk_size=80, chunk_overlap=10, include_provenance=True)
    for _, content, kind, _, source in chunks:
        if kind != "attachment":
            continue
        assert source["page_start"] == 2 and source["page_end"] == 3
        assert source["page_basis"] == "rhwp_layout" and source["page_mapping_version"] == REVISION
        for span in source["spans"]:
            raw = content[source["content_offset"]:]
            assert raw[span["start"]:span["end"]] == text[span["source_start"]:span["source_end"]]
            assert span["source_location"]["paragraph_index"] == 8


def test_duplicate_binary_keeps_each_placement_and_unmatched_picture_requires_review(tmp_path, monkeypatch):
    output = io.BytesIO()
    Image.new("RGB", (180, 100), "blue").save(output, "PNG")
    binary = tmp_path / "BIN0001.png"
    binary.write_bytes(output.getvalue())
    monkeypatch.setattr(hwp, "read_document", lambda *_: {"blocks": [
        {"type": "image_reference", "binaryId": 1, "source": location()},
        {"type": "paragraph", "text": "중간", "source": location()},
        {"type": "image_reference", "binaryId": 1, "source": location()},
        {"type": "image_reference", "binaryId": 99, "source": location()}],
        "binaries": [{"filename": binary.name, "storage_path": str(binary)}]})
    calls = []
    result = hwp.extract_hwp_structured(b"source", "test.hwp", assets_root=tmp_path,
                                       image_analyzer=lambda *_: calls.append(1) or {"description": "설명"})
    assert len(calls) == 1
    assert [a["figure"]["number"] for a in result["binary_assets"]] == [1, 2]
    assert result["quality"]["imageReferenceCount"] == 3 and result["quality"]["imageReviewCount"] == 1
    assert result["review_required"]
    figures = [block for block in result["document"]["blocks"] if block["kind"] == "figure"]
    assert [block["image"]["binary_id"] for block in figures] == [1, 1, 99]
    assert result["quality"]["textTokenF1"] is None
    assert result["quality"]["validationStatus"] == "structure_only"


def test_partial_region_result_keeps_safe_ocr_and_separates_generated_description(tmp_path, monkeypatch):
    output = io.BytesIO()
    Image.new("RGB", (180, 100), "blue").save(output, "PNG")
    binary = tmp_path / "BIN0001.png"
    binary.write_bytes(output.getvalue())
    monkeypatch.setattr(hwp, "read_document", lambda *_: {"blocks": [
        {"type": "paragraph", "text": "앞", "source": location()},
        {"type": "image_reference", "binaryId": 1, "source": location()},
        {"type": "paragraph", "text": "뒤", "source": location()}],
        "binaries": [{"filename": binary.name, "storage_path": str(binary)}]})
    analysis = {"engine": "regions", "safePartial": True, "requiresReview": True,
                "searchText": "[그림 원문] 신청 10월 20일\n[그림 설명] 검증된 부분 설명"}
    result = hwp.extract_hwp_structured(b"source", "test.hwp", assets_root=tmp_path,
                                       image_analyzer=lambda *_: analysis)
    text = result["markdown"]
    assert text == "앞\n\n뒤"
    assert result["review_required"]
    recorded = result["binary_assets"][0]["analysis"]
    assert {key: recorded[key] for key in analysis} == analysis
    assert [part["kind"] for part in result["document"]["blocks"]] == ["text", "figure", "text"]


def test_page_map_collects_spanning_tables_without_treating_printed_numbers_as_file_pages():
    dump = """=== 페이지 1 (global_idx=0, section=2, page_num=10) ===
    Table          pi=8 ci=0
=== 페이지 2 (global_idx=1, section=2, page_num=11) ===
    PartialTable   pi=8 ci=0
    FullParagraph  pi=9
"""
    assert _page_locations(dump) == {(2, 8): {1, 2}, (2, 9): {2}}


def test_read_pages_returns_computed_text_and_source_image(monkeypatch):
    monkeypatch.setattr("extractors.rhwp_reader.query_pages", lambda *_, images=False: {
        "page_count": 3, "pages": [{"page": 2, "page_basis": "rhwp_layout", "text": "표 셀 원문", "image": b"source-pixels" if images else None}]})
    pages, count = read_pages(b"original", "안내.hwpx", 2)
    assert count == 3 and pages[0]["text"] == "표 셀 원문" and pages[0]["image"] == b"source-pixels"
    assert pages[0]["pagination_status"] == "computed_unverified"
    with pytest.raises(ValueError):
        read_pages(b"original", "안내.hwpx", 1, True)


def test_native_manifest_cannot_escape_output_and_header_anchor_is_not_a_page(tmp_path, monkeypatch):
    import json
    output = tmp_path / "output"
    output.mkdir()
    monkeypatch.setattr("extractors.rhwp_reader._run", lambda *_: "")
    manifest = {"schema_version": 1, "revision": REVISION, "binaries": [], "blocks": [
        {"type": "paragraph", "text": "머리말", "source": {"section_index": 0, "paragraph_index": 1,
         "path": [{"kind": "header"}]}}]}
    (output / "structure.json").write_text(json.dumps(manifest))
    (output / "page-items.txt").write_text("=== 페이지 1 (global_idx=0, section=0, page_num=1) ===\n    FullParagraph  pi=1")
    assert read_document(b"original", "test.hwp", output)["blocks"][0]["source"]["page_start"] is None
    outside = tmp_path / "outside"
    outside.write_bytes(b"secret")
    manifest["binaries"] = [{"path": "../outside"}]
    (output / "structure.json").write_text(json.dumps(manifest))
    with pytest.raises(ValueError, match="바이너리 경로"):
        read_document(b"original", "test.hwp", output)
