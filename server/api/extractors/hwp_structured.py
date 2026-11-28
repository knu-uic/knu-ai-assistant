"""HWP/HWPX 원본을 rhwp 단일 코어로 읽고 원문 순서와 위치를 보존한다."""
from __future__ import annotations

import hashlib
import io
import json
import re
from collections import Counter
from pathlib import Path
from typing import Callable

import olefile
from PIL import Image
from extractors.hwp_bindata import binary_type as _binary_type, decompress_bindata as _decompress_bindata
from extractors.image_analysis import analysis_text
from extractors.rhwp_reader import read_document, walk_blocks, original_text, REVISION


ImageAnalyzer = Callable[[bytes, str, str, str], dict]
ProgressCallback = Callable[[dict], None]


def _unicode_scalar_text(value: str) -> str:
    """UTF-16 서로게이트 쌍을 합치고 단독 조각은 U+FFFD로 치환한다."""
    if value is None:
        return ""
    if not isinstance(value, str):
        value = str(value)
    output: list[str] = []
    index = 0
    while index < len(value):
        code = ord(value[index])
        if 0xD800 <= code <= 0xDBFF:
            if index + 1 < len(value):
                low = ord(value[index + 1])
                if 0xDC00 <= low <= 0xDFFF:
                    output.append(chr(0x10000 + ((code - 0xD800) << 10) + low - 0xDC00))
                    index += 2
                    continue
            output.append("\uFFFD")
        elif 0xDC00 <= code <= 0xDFFF:
            output.append("\uFFFD")
        else:
            output.append(value[index])
        index += 1
    return "".join(output)


def _json_safe(value):
    if isinstance(value, str):
        return _unicode_scalar_text(value)
    if isinstance(value, list):
        return [_json_safe(item) for item in value]
    if isinstance(value, dict):
        return {key: _json_safe(item) for key, item in value.items()}
    return value


def _safe_name(value: str) -> str:
    cleaned = re.sub(r"[^0-9A-Za-z가-힣._-]+", "_", value).strip("._")
    return cleaned or "attachment.hwp"


def _token_counter(text: str) -> Counter[str]:
    return Counter(re.findall(r"[가-힣A-Za-z0-9]+", (text or "").lower()))


def _counter_f1(primary: str, secondary: str) -> float:
    left = _token_counter(primary)
    right = _token_counter(secondary)
    if not left and not right:
        return 1.0
    if not left or not right:
        return 0.0
    overlap = sum((left & right).values())
    precision = overlap / sum(left.values())
    recall = overlap / sum(right.values())
    return 2 * precision * recall / (precision + recall) if precision + recall else 0.0


def _bindata_id(stream_name: str) -> int | None:
    """HWP BinData names encode the 16-bit BinItem reference in hexadecimal.

    Parse the entire name: a decimal digit prefix aliases BIN000A to zero and
    BIN0043 to 43, binding pictures to unrelated text/table placements.
    Unknown names stay unbound rather than receiving a guessed reference.
    """
    match = re.fullmatch(r"BIN([0-9A-F]{4})", Path(stream_name).stem, re.I)
    return (int(match.group(1), 16) or None) if match else None


def _block_context_text(block: dict) -> str:
    if block.get("type") == "table":
        return " | ".join(
            str(cell.get("text") or "").strip()
            for cell in block.get("cells") or []
            if str(cell.get("text") or "").strip() and "[그림]" not in str(cell.get("text"))
        )
    return str(block.get("text") or block.get("alt") or "").strip()


def _clip_context(value: str, limit: int = 900) -> str:
    value = re.sub(r"\s+", " ", value or "").strip()
    if len(value) <= limit:
        return value
    return value[:limit].rstrip() + "…"


def _nearest_context(blocks: list[dict], index: int, direction: int) -> str:
    values: list[str] = []
    cursor = index + direction
    while 0 <= cursor < len(blocks) and len(values) < 2:
        text = _clip_context(_block_context_text(blocks[cursor]), 500)
        if text:
            values.append(text)
        cursor += direction
    if direction < 0:
        values.reverse()
    return "\n".join(values)


def _number_figure_placements(blocks: list[dict], picture_ids: list[int]) -> list[dict]:
    """Number every [그림] and bind it to its real BinData record + context."""
    snapshots = json.loads(json.dumps(blocks, ensure_ascii=False))
    figures: list[dict] = []
    reference_index = 0

    def replace_markers(text: str, block_index: int, cell: dict | None = None) -> str:
        nonlocal reference_index

        def replacement(_match: re.Match) -> str:
            nonlocal reference_index
            number = len(figures) + 1
            binary_id = picture_ids[reference_index] if reference_index < len(picture_ids) else None
            reference_index += 1
            location = ""
            if cell is not None:
                row_cells = [
                    str(candidate.get("text") or "").strip()
                    for candidate in snapshots[block_index].get("cells") or []
                    if candidate.get("row") == cell.get("row")
                    and str(candidate.get("text") or "").strip()
                ]
                location = " | ".join(row_cells)
            if not location:
                location = str(text or "").strip()
            before = _nearest_context(snapshots, block_index, -1)
            after = _nearest_context(snapshots, block_index, 1)
            context = "\n".join(
                part for part in (
                    f"[앞 문맥] {before}" if before else "",
                    f"[그림 위치] {_clip_context(location)}" if location else "",
                    f"[뒤 문맥] {after}" if after else "",
                ) if part
            )
            figures.append({
                "number": number,
                "label": f"그림 {number}",
                "binaryId": binary_id,
                "blockIndex": block_index,
                "cell": (
                    {"row": cell.get("row"), "column": cell.get("column")}
                    if cell is not None else None
                ),
                "context": context,
                "matchMethod": "hwp_picture_record_bin_item_id" if binary_id else "unmatched",
                "matchConfidence": 1.0 if binary_id else 0.0,
            })
            return f"[그림 {number}]"

        return re.sub(r"\[그림\]", replacement, text or "")

    for block_index, block in enumerate(blocks):
        if block.get("type") == "table":
            for cell in block.get("cells") or []:
                cell["text"] = replace_markers(str(cell.get("text") or ""), block_index, cell)
        elif block.get("type") == "image_reference":
            label = replace_markers("[그림]", block_index)
            block["alt"] = label.strip("[]")
        elif "[그림]" in str(block.get("text") or ""):
            block["text"] = replace_markers(str(block.get("text") or ""), block_index)
    return figures


def _number_markdown_figures(text: str, count: int) -> str:
    number = 0

    def replacement(_match: re.Match) -> str:
        nonlocal number
        number += 1
        return f"[그림 {number}]" if number <= count else "[그림]"

    return re.sub(r"\[그림\]", replacement, text or "")


def _figure_appendix(figures: list[dict]) -> str:
    entries: list[str] = []
    for figure in figures:
        analysis = figure.get("analysis") if isinstance(figure.get("analysis"), dict) else {}
        search_text = str(analysis.get("searchText") or "").strip()
        if not search_text or analysis.get("requiresReview"):
            continue
        entries.append(
            f"### [그림 {figure['number']}]\n\n"
            f"{figure.get('context', '').strip()}\n\n"
            f"[그림 설명] {search_text}"
        )
    if not entries:
        return ""
    return "## 문서 그림 설명\n\n" + "\n\n".join(entries)


def _figure_inline_text(figure: dict, *, html_breaks: bool = False) -> str:
    """검수를 통과한 그림 설명을 원래 배치 표시 직후에 넣는다."""
    analysis = figure.get("analysis") if isinstance(figure.get("analysis"), dict) else {}
    if analysis.get("engine") == "regions" and analysis.get("safePartial"):
        value = str(analysis.get("searchText") or "")
        return value.replace("\n", "<br>") if html_breaks else value
    if analysis.get("requiresReview"):
        return ""
    description = str(analysis.get("description") or "").strip()
    ocr_text = str(analysis.get("ocrText") or "").strip()
    if not description and not ocr_text:
        description = str(analysis.get("searchText") or "").strip()
    lines = []
    if description:
        lines.append(f"[그림 설명] {description}")
    if ocr_text and ocr_text != description:
        lines.append(f"[그림 내 텍스트] {ocr_text}")
    separator = "<br>" if html_breaks else "\n"
    return separator.join(lines)


def _insert_figure_descriptions(text: str, figures: list[dict], *, markdown: bool) -> str:
    """번호가 붙은 그림 표시 바로 뒤에 문맥 기반 설명을 삽입한다.

    HWP 그림은 표 셀 안에 들어 있는 경우가 많다. Markdown 표를 깨지
    않도록 Markdown 출력은 ``<br>``로, 일반 텍스트는 줄바꿈으로 연결한다.
    """
    output = text or ""
    for figure in figures:
        number = int(figure["number"])
        marker = f"[그림 {number}]"
        inline = _figure_inline_text(figure, html_breaks=markdown)
        if not inline:
            continue
        replacement = f"{marker}{'<br>' if markdown else chr(10)}{inline}"
        output = output.replace(marker, replacement, 1)
    return output


def _figure_search_contents(figures: list[dict]) -> list[dict]:
    contents: list[dict] = []
    for figure in figures:
        analysis = figure.get("analysis") if isinstance(figure.get("analysis"), dict) else {}
        search_text = str(analysis.get("searchText") or "").strip()
        if not search_text or analysis.get("requiresReview"):
            continue
        contents.append({
            "number": figure["number"],
            "filename": figure.get("filename"),
            "text": (
                f"[그림 {figure['number']}]\n{figure.get('marker') or ''}\n"
                f"{figure.get('context', '').strip()}\n"
                f"[그림 설명] {search_text}"
            ).strip(),
        })
    return contents


def _extract_binaries(
    data: bytes,
    bundle_dir: Path,
    image_analyzer: ImageAnalyzer | None,
    validation_text: str,
    figures_by_binary_id: dict[int, dict] | None = None,
    progress_callback: ProgressCallback | None = None,
    native_binaries: list[dict] | None = None,
) -> tuple[list[dict], dict]:
    binary_dir = bundle_dir / "images"
    binary_dir.mkdir(parents=True, exist_ok=True)
    assets: list[dict] = []
    analysis_cache: dict[str, dict] = {}
    raster_count = 0
    analyzed_count = 0
    music_count = 0

    if native_binaries is None:
        # Retained for low-level asset callers/tests; production uses rhwp bytes.
        with olefile.OleFileIO(io.BytesIO(data)) as document:
            binaries = [("/".join(parts), _decompress_bindata(document.openstream("/".join(parts)).read()), _bindata_id("/".join(parts)))
                        for parts in sorted(document.listdir()) if parts and parts[0] == "BinData"]
    else:
        binaries = [(binary["filename"], Path(binary["storage_path"]), binary.get("binaryId", _bindata_id(binary["filename"])))
                    for binary in native_binaries]
    raster_total = 0
    extracted_rasters = 0
    analyzable_total = 0
    prepared: list[tuple] = []
    for stream_name, binary, binary_id in binaries:
        if isinstance(binary, Path):
            with binary.open("rb") as source:
                header = source.read(512)
        else:
            header = binary[:512]
        suffix, mime, is_raster = _binary_type(stream_name, header)
        raster_total += int(is_raster)
        preview_info = None
        if is_raster:
            try:
                # Only dimensions are needed here. The shared recognizer reads
                # the original pixels; decoding/resizing a second preview wastes RAM.
                with Image.open(binary if isinstance(binary, Path) else io.BytesIO(binary)) as image:
                    width, height = image.size
                preview_info = (width, height)
                if image_analyzer and (figures_by_binary_id or {}).get(binary_id) and width >= 96 and height >= 40 and width * height >= 12_000:
                    analyzable_total += 1
            except Exception:
                preview_info = None
        prepared.append((stream_name, binary, suffix, mime, is_raster, preview_info, binary_id))
    if progress_callback:
        progress_callback({"step": "internal_images", "status": "processing", "completed": 0, "total": raster_total})
        progress_callback({"step": "image_analysis", "status": "pending" if analyzable_total else "complete", "completed": 0, "total": analyzable_total})

    for order, (stream_name, binary, suffix, mime, is_raster, preview_info, binary_id) in enumerate(prepared):
        if isinstance(binary, Path):
            binary = binary.read_bytes()
        digest = hashlib.sha256(binary).hexdigest()
        output_name = f"{Path(stream_name).stem}_{digest[:12]}{suffix}"
        output_path = binary_dir / output_name
        if not output_path.exists():
            output_path.write_bytes(binary)

        analysis: dict = {}
        figure = (figures_by_binary_id or {}).get(binary_id) if binary_id is not None else None
        if figure and not is_raster:
            if mime in {"image/wmf", "image/emf", "image/svg+xml", "application/postscript"}:
                analysis = {"status": "skipped", "skipReason": "vector_analysis_disabled"}
            else:
                analysis = {"requiresReview": True, "reviewReason": "unsupported_image_format"}
        width = height = None
        if is_raster:
            raster_count += 1
            extracted_rasters += 1
            if progress_callback:
                progress_callback({"step": "internal_images", "status": "complete" if extracted_rasters >= raster_total else "processing", "completed": extracted_rasters, "total": raster_total})
            try:
                if preview_info is None:
                    raise RuntimeError("이미지 미리보기를 생성하지 못함")
                width, height = preview_info
                # 아이콘/선 조각은 원본만 보존하고 VLM 노이즈를 만들지 않는다.
                should_analyze = bool(figure) and width >= 96 and height >= 40 and width * height >= 12_000
                if image_analyzer and should_analyze:
                    if progress_callback:
                        progress_callback({"step": "image_analysis", "status": "processing", "completed": analyzed_count, "total": analyzable_total, "current": Path(stream_name).name})
                    analysis_path = output_path.with_suffix(output_path.suffix + ".analysis.json")
                    if digest not in analysis_cache:
                        # Disk results depend on model settings, context and
                        # nested crop availability. Reuse only within this
                        # extraction, never a stale disabled/failed cache.
                        if digest not in analysis_cache:
                            analysis_cache[digest] = _json_safe(image_analyzer(
                                binary,
                                mime,
                                Path(stream_name).name,
                                str((figure or {}).get("context") or ""),
                            ))
                            analysis_path.write_text(
                                json.dumps(analysis_cache[digest], ensure_ascii=False),
                                encoding="utf-8",
                            )
                    analysis = analysis_cache[digest]
                    if analysis.get("kind") == "music_score":
                        music = analysis.get("music") if isinstance(analysis.get("music"), dict) else {}
                        candidates = re.findall(
                            r"([가-힣 ]{2,12})\s*작사\s+([가-힣 ]{2,12})\s*작곡",
                            validation_text,
                        )
                        if len(candidates) == 1:
                            lyricist, composer = (
                                re.sub(r"\s+", "", value) for value in candidates[0]
                            )
                            raw_lyricist = re.sub(r"\s+", "", str(music.get("lyricist") or ""))
                            raw_composer = re.sub(r"\s+", "", str(music.get("composer") or ""))
                            contradictions = []
                            if raw_lyricist and raw_lyricist != lyricist:
                                contradictions.append("lyricist")
                            if raw_composer and raw_composer != composer:
                                contradictions.append("composer")
                            music.update({
                                "lyricist": lyricist,
                                "composer": composer,
                                "notationStatus": "preserved_as_image",
                            })
                            analysis["music"] = music
                            analysis["searchText"] = " ".join(
                                value for value in (
                                    str(music.get("title") or ""), lyricist, composer
                                ) if value
                            )
                            if contradictions:
                                analysis.update({
                                    "requiresReview": True,
                                    "reviewReason": "vlm_conflicts_with_hwp_text",
                                    "contradictingFields": contradictions,
                                    "correctedFromDocumentText": True,
                                })
                        else:
                            analysis["searchText"] = ""
                            analysis["requiresReview"] = True
                            analysis["reviewReason"] = "music_context_not_unique"
                    else:
                        analysis["searchText"] = analysis_text(analysis)
                    if figure:
                        analysis["figureNumber"] = figure["number"]
                        analysis["documentContext"] = figure.get("context", "")
                    analyzed_count += 1
                    if progress_callback:
                        progress_callback({"step": "image_analysis", "status": "complete" if analyzed_count >= analyzable_total else "processing", "completed": analyzed_count, "total": analyzable_total, "current": Path(stream_name).name})
                    if analysis.get("kind") == "music_score":
                        music_count += 1
            except Exception as error:
                analysis = {"status": "failed", "requiresReview": True, "error": f"{type(error).__name__}: {error}"}
                if getattr(error, "diagnostics", None):
                    analysis["failure"] = error.diagnostics

        asset = {
            "kind": "attachment_hwp_image" if is_raster else "attachment_hwp_binary",
            "filename": Path(stream_name).name,
            "storage_path": str(output_path),
            "mime_type": mime,
            "sha256": digest,
            "width": width,
            "height": height,
            "analysis": analysis,
            "binaryId": binary_id,
            "figure": (
                {
                    "number": figure["number"],
                    "label": figure["label"],
                    "blockIndex": figure["blockIndex"],
                    "cell": figure.get("cell"),
                    "context": figure.get("context", ""),
                    "matchMethod": figure["matchMethod"],
                    "matchConfidence": figure["matchConfidence"],
                }
                if figure else None
            ),
            "order_idx": order,
        }
        assets.append(asset)
        if figure:
            figure.update({
                "filename": asset["filename"],
                "storagePath": asset["storage_path"],
                "mimeType": asset["mime_type"],
                "sha256": asset["sha256"],
                "width": width,
                "height": height,
                "analysis": analysis,
            })

    stats = {
        "binaryCount": len(assets),
        "rasterImageCount": raster_count,
        "uniqueAnalyzedImageCount": len(analysis_cache),
        "analyzedReferenceCount": analyzed_count,
        "musicScoreCount": music_count,
        "binaryExtractionRatio": 1.0,
    }
    return assets, stats


def _prepare_figures(blocks: list[dict], source_digest: str | None = None) -> list[dict]:
    leaves = [b for b in walk_blocks(blocks) if b.get("type") != "table"]
    figures = []
    for index, block in enumerate(leaves):
        if block.get("type") != "image_reference":
            continue
        number = len(figures) + 1
        block["text"] = f"[그림 {number}]"
        before = _nearest_context(leaves, index, -1)
        after = _nearest_context(leaves, index, 1)
        source = block.get("source") or {}
        cells = [p for p in source.get("path") or [] if p.get("kind") == "cell"]
        marker = f"[그림 {number} · {source_digest[:12]}]" if source_digest else block["text"]
        figure = {"number": number, "label": f"그림 {number}", "marker": marker,
                  "binaryId": block.get("binaryId"), "blockIndex": index,
                  "cell": cells[-1] if cells else None, "source": source,
                  "crop": block.get("crop"), "matchMethod": "rhwp_bin_data_id", "matchConfidence": 1.0,
                  "context": "\n".join(part for part in (
                      f"[앞 문맥] {before}" if before else "", f"[뒤 문맥] {after}" if after else "") if part)}
        figures.append(figure)
    return figures


def _render_document(blocks, figures, filename, digest, native):
    from office_engine.blocks import from_native_hwp,build
    from extractors.hwp_charts import chart_metadata_text,chart_data_text
    document=build(from_native_hwp(blocks,digest,figures,chart_text=lambda n:chart_metadata_text(n)+'\n'+chart_data_text(n)),filename=filename,source_digest=digest,
        page_count=native.get('page_count'),page_basis=native.get('page_basis'),pagination_status='computed_unverified',page_mapping_version=REVISION)
    return document['text'],document


def extract_hwp_structured(data: bytes, filename: str, *, secondary_text: str | None = None,
                           assets_root: Path, image_analyzer: ImageAnalyzer | None = None,
                           acceptance_threshold: float = 0.94,
                           progress_callback: ProgressCallback | None = None) -> dict:
    """Common HWP/HWPX path; original facts and generated descriptions stay ordered."""
    digest = hashlib.sha256(data).hexdigest()
    bundle = assets_root / "hwp" / digest
    bundle.mkdir(parents=True, exist_ok=True)
    original_path = bundle / _safe_name(filename)
    original_path.write_bytes(data)
    native = read_document(data, filename, bundle / "native")
    blocks = native["blocks"]
    from extractors.hwp_charts import prepare_chart_contexts
    prepare_chart_contexts(blocks, digest)
    source_text = original_text(blocks)
    figures = _prepare_figures(blocks, digest)
    if progress_callback:
        progress_callback({"step": "document_structure", "status": "complete"})
    grouped = {}
    for figure in figures:
        grouped.setdefault(figure.get("binaryId"), []).append(figure)
    representatives = {}
    for binary_id, placements in grouped.items():
        representatives[binary_id] = {**placements[0], "context": "\n".join(
            dict.fromkeys(f["context"] for f in placements if f.get("context")))[:1800]}
    assets, stats = _extract_binaries(data, bundle, image_analyzer, source_text,
                                    representatives, progress_callback, native.get("binaries") or [])
    by_id = {a.get("binaryId"): a for a in assets}
    expanded = []
    for asset in assets:
        placements = grouped.get(asset.get("binaryId")) or []
        if not placements:
            expanded.append(asset)
        for figure in placements:
            analysis = asset.get("analysis") or {}
            figure.update(filename=asset["filename"], storagePath=asset["storage_path"],
                          mimeType=asset["mime_type"], sha256=asset["sha256"],
                          width=asset["width"], height=asset["height"], analysis=analysis)
            expanded.append({**asset, "figure": {k: v for k, v in figure.items() if k != "analysis"},
                             "order_idx": len(expanded)})
    external = {item["binaryId"]: item for item in native.get("external_references") or []}
    for figure in figures:
        if figure.get("binaryId") not in by_id:
            reference = external.get(figure.get("binaryId"))
            figure["analysis"] = {"requiresReview": True, "reviewReason": "external_image_not_embedded" if reference else "missing_image_binary"}
            if reference:
                figure["externalReference"] = reference
    for parent in list(expanded):
        for child in (parent.get("analysis") or {}).get("derived_assets") or []:
            expanded.append({**child, "figure": {**(child.get("figure") or {}),
                            "parentBinaryId": parent.get("binaryId")}})
    markdown, document = _render_document(blocks, figures, filename, digest, native)
    table_blocks = [b for b in walk_blocks(blocks) if b.get("type") == "table"]
    cells = [c for b in table_blocks for c in b.get("cells") or []]
    valid = sum(0 <= c["row"] < b["rows"] and 0 <= c["column"] < b["columns"]
                and 1 <= c["rowSpan"] <= b["rows"] - c["row"]
                and 1 <= c["columnSpan"] <= b["columns"] - c["column"]
                for b in table_blocks for c in b.get("cells") or [])
    integrity = valid / len(cells) if cells else 1.0
    agreement = _counter_f1(source_text, secondary_text) if secondary_text is not None else None
    failed_images = [f for f in figures if (f.get("analysis") or {}).get("requiresReview")
                     or (f.get("analysis") or {}).get("status") in {"failed", "partial", "blocked"}]
    unsupported = [b for b in walk_blocks(blocks) if b.get("type") == "unsupported_control"]
    charts = [b for b in walk_blocks(blocks) if b.get("type") == "chart"]
    failed_chart_data = [b for b in charts if b.get("dataStatus") != "parsed"]
    failed_chart_metadata = [b for b in charts if b.get("metadataStatus") != "parsed"]
    context_charts = [b for b in charts if b.get("contextStatus") == "requires_context"]
    failed_charts = [b for b in charts if b.get("dataStatus") != "parsed" or b.get("metadataStatus") != "parsed" or b.get("contextStatus") == "requires_context"]
    embedded_objects = [b for b in walk_blocks(blocks) if b.get("type") == "embedded_object"]
    reasons = []
    if agreement is not None and agreement < acceptance_threshold:
        reasons.append("hwp_cross_validation_below_threshold")
    if integrity < 1.0 or unsupported:
        reasons.append("hwp_structure_requires_review")
    if failed_images:
        reasons.append("image_analysis_requires_review")
    if failed_chart_data:
        reasons.append("chart_data_requires_review")
    if failed_chart_metadata:
        reasons.append("chart_metadata_requires_review")
    if context_charts:
        reasons.append("chart_context_requires_review")
    if embedded_objects:
        reasons.append("embedded_object_requires_review")
    quality = {"engine": "rhwp", "coreVersion": native.get("core_version"), "revision": REVISION,
               "status": "review_required" if reasons else "accepted", "score": agreement,
               "acceptanceThreshold": acceptance_threshold, "textTokenF1": agreement,
               "validationStatus": "raw_text_compared" if agreement is not None else "structure_only",
               "primaryTextCharacters": len(source_text), "tableIntegrity": integrity,
               "tableCount": len(table_blocks), "tableCellCount": len(cells),
               "paragraphCount": sum(b.get("type") == "paragraph" for b in walk_blocks(blocks)),
               "imageReferenceCount": len(figures), "imageReviewCount": len(failed_images),
               "vectorSkippedReferenceCount": sum((f.get("analysis") or {}).get("skipReason") == "vector_analysis_disabled" for f in figures),
               "chartCount": len(charts), "chartReviewCount": len(failed_charts),
               "chartDataReviewCount": len(failed_chart_data), "chartMetadataReviewCount": len(failed_chart_metadata),
               "chartContextReviewCount": len(context_charts),
               "embeddedObjectReviewCount": len(embedded_objects),
               "unsupportedControlCount": len(unsupported), "reviewReasons": reasons, **stats}
    structure = {"schemaVersion": "codmes-hwp-2", "source": {"filename": filename, "sha256": digest,
                 "bytes": len(data), "format": document["format"], "formatVersion": native.get("format_version")},
                 "quality": quality, "blocks": blocks, "figures": figures, "binaries": expanded,
                 "document": document}
    structure_path, markdown_path = bundle / "document.json", bundle / "document.md"
    with structure_path.open("w", encoding="utf-8") as output:
        json.dump(structure, output, ensure_ascii=False)
    markdown_path.write_text(markdown, encoding="utf-8")
    return {"markdown": markdown, "primary_text": source_text, "quality": quality,
            "review_required": bool(reasons), "review_reasons": reasons, "bundle_dir": str(bundle),
            "original_path": str(original_path), "structure_path": str(structure_path),
            "markdown_path": str(markdown_path), "binary_assets": expanded, "document": document,
            "figure_contents": _figure_search_contents(figures) + [fragment for figure in figures
                                if not (figure.get("analysis") or {}).get("requiresReview")
                                   or (figure.get("analysis") or {}).get("safePartial")
                                for fragment in (figure.get("analysis") or {}).get("figure_contents") or []]}
