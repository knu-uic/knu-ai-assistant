"""HWP/HWPX content for readers and search; native locations stay in metadata.

rhwp's ordered nodes remain the source of truth. This is serialization, not a
second document parser: HTML preserves native table spans and nested controls.
"""
from __future__ import annotations

from collections import Counter
import hashlib
from html import escape
import io
import json
from pathlib import Path
import re

from PIL import Image

from extractors.rhwp_reader import REVISION, original_text, read_document, walk_blocks


def _json(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"))


def serialize_native_blocks(blocks, digest):
    from office_engine.blocks import from_native_hwp,build
    from extractors.hwp_charts import chart_metadata_text,chart_data_text
    document=build(from_native_hwp(blocks,digest,chart_text=lambda n:chart_metadata_text(n)+'\n'+chart_data_text(n)),source_digest=digest)
    return document['text'],document['blocks']


def extract_hwp_native(data, filename, *, assets_root, image_analyzer=None,
                       secondary_text=None, secondary_audit_reason=None, progress_callback=None):
    digest = hashlib.sha256(data).hexdigest()
    bundle = Path(assets_root) / "hwp" / digest
    bundle.mkdir(parents=True, exist_ok=True)
    safe_name = re.sub(r"[^\w.()-]+", "_", Path(filename).name) or "attachment.hwp"
    original_path = bundle / safe_name
    original_path.write_bytes(data)
    # Reuse the existing HWP chart data adapter, not an Office document parser.
    native = read_document(data, filename, bundle / "native", resolve_chart_data=True)
    blocks = native.get("blocks") or []
    source_text = original_text(blocks)
    binaries = {b["binaryId"]: b for b in native.get("binaries") or []}
    assets, reasons, analyses = [], [], {}
    refs = [b for b in walk_blocks(blocks) if b.get("type") == "image_reference"]

    def progress(step, status, **extra):
        if progress_callback:
            progress_callback({"step": step, "status": status, **extra})

    progress("document_structure", "complete")
    progress("internal_images", "complete", completed=len(binaries), total=len(binaries))
    completed = 0
    for number, node in enumerate(refs, 1):
        node["figure_marker"] = f"[그림 {number} · {digest[:12]}]"
        node["figure_number"] = number
    for index, top in enumerate(blocks):
        context = original_text(blocks[max(0, index - 1):index + 2])[:1800]
        for node in walk_blocks([top]):
            if node.get("type") != "image_reference":
                continue
            binary = binaries.get(node.get("binaryId"))
            if not binary:
                node["image_analysis"] = {"status": "blocked", "error": "missing_image_binary"}
                reasons.append("missing_image_binary")
                continue
            path = Path(binary["storage_path"])
            content = path.read_bytes()
            analysis = {}
            asset_mime = "application/octet-stream"
            try:
                with Image.open(io.BytesIO(content)) as image:
                    width, height = image.size
                    mime = Image.MIME.get(image.format, "application/octet-stream")
                    asset_mime = mime
                    node["image_asset"] = {"filename": binary["filename"], "sha256":hashlib.sha256(content).hexdigest(), "width": width, "height": height}
                    if image_analyzer and width >= 96 and height >= 40 and width * height >= 12000:
                        progress("image_analysis", "processing", completed=completed, total=len(refs), current=binary["filename"])
                        # BMP/TIFF inputs are not supported by every VLM transport.
                        # Preserve the original asset; send identical pixels as PNG.
                        if image.format not in {"PNG", "JPEG", "WEBP"}:
                            output = io.BytesIO()
                            image.save(output, format="PNG")
                            content, mime = output.getvalue(), "image/png"
                        key = (hashlib.sha256(content).hexdigest(), context)
                        if key not in analyses:
                            analyses[key] = image_analyzer(content, mime, binary["filename"], context)
                        analysis = analyses[key]
                    else:
                        analysis = {"status": "skipped", "skipReason": "small_image" if image_analyzer else "analysis_not_requested"}
            except (OSError, ValueError):
                vector = path.suffix.lower() in {".wmf", ".emf", ".svg", ".eps"}
                analysis = {"status": "skipped", "skipReason": "vector_analysis_disabled"} if vector else {
                    "status": "blocked", "error": "image_decode_failed"}
            except Exception as error:
                analysis = {"status": "failed", "error": str(error)}
            failed = analysis.get("requiresReview") or analysis.get("status") in {"blocked", "failed", "partial"}
            if failed:
                reasons.append("image_analysis_requires_review")
            # Failed generated text must not enter retrieval as accepted facts.
            node["image_analysis"] = analysis if not failed or analysis.get("safePartial") else {
                k: v for k, v in analysis.items() if k in {"status", "error", "requiresReview", "reviewReason"}}
            asset = {"kind": "attachment_hwp_image", "filename": binary["filename"],
                     "storage_path": str(path), "binaryId": node["binaryId"],
                     "mime_type": asset_mime,
                     "analysis": analysis, "extracted_text": "", "order_idx": len(assets),
                     "figure": {"binaryId": node["binaryId"], "number": node["figure_number"],
                                "label": f"그림 {node['figure_number']}", "source": node["source"],
                                "marker": node["figure_marker"], "context": context,
                                "placement": node.get("placement", "picture")}}
            assets.append(asset)
            assets.extend(analysis.get("derived_assets") or [])
            completed += 1
            progress("image_analysis", "processing", completed=completed, total=len(refs))
    progress("image_analysis", "complete", completed=completed, total=len(refs))
    placed = {a.get("binaryId") for a in assets}
    for binary in native.get("binaries") or []:
        if binary["binaryId"] not in placed:
            assets.append({"kind": "attachment_hwp_binary", "filename": binary["filename"],
                           "storage_path": binary["storage_path"], "binaryId": binary["binaryId"],
                           "mime_type": "application/octet-stream", "extracted_text": ""})

    text, spans = serialize_native_blocks(blocks, digest)
    agreement = None
    if secondary_text is not None:
        tokens = lambda value: Counter(re.findall(r"[가-힣A-Za-z0-9]+", value.lower()))
        left, right = tokens(source_text), tokens(secondary_text)
        agreement = 2 * sum((left & right).values()) / (sum(left.values()) + sum(right.values())) if left or right else 1.0
        if agreement < 0.94:
            reasons.append("hwp_cross_validation_below_threshold")
    charts = [b for b in walk_blocks(blocks) if b.get("type") == "chart"]
    tables = [b for b in walk_blocks(blocks) if b.get("type") == "table"]
    if any(b.get("dataStatus") != "parsed" for b in charts):
        reasons.append("chart_data_requires_review")
    if any(b.get("metadataStatus") != "parsed" for b in charts):
        reasons.append("chart_metadata_requires_review")
    if any(b.get("type") in {"embedded_object", "unsupported_control"} for b in walk_blocks(blocks)):
        reasons.append("hwp_structure_requires_review")
    reasons = list(dict.fromkeys(reasons))
    quality = {"engine": "rhwp", "representation": "markdown", "textTokenF1": agreement,
               "secondaryAudit": {"status": "compared" if secondary_text is not None else "unavailable",
                                  "reason": secondary_audit_reason if secondary_text is None else None},
               "status": "review_required" if reasons else "raw_extracted",
               "imageReferenceCount": len(refs), "imageAnalysisAttemptCount": len(analyses),
               "imageAnalyzedCount": sum(a.get('status') == 'complete' and not a.get('requiresReview') for a in analyses.values()),
               "tableCount": len(tables),
               "tableCellCount": sum(len(b.get("cells") or []) for b in tables),
               "chartCount": len(charts),
               "reviewReasons": reasons}
    document = {"version": 3, "content_format": "blocks", "filename": filename, "format": Path(filename).suffix.lstrip("."),
                "sha256": digest, "page_count": native.get("page_count"), "page_basis": native.get("page_basis"),
                "pagination_status": "computed_unverified", "page_mapping_version": REVISION, "blocks": spans}
    structure_path, text_path = bundle / "document.json", bundle / "document.md"
    structure_path.write_text(_json({"native": native, "document": document, "quality": quality}), encoding="utf-8")
    text_path.write_text(text, encoding="utf-8")
    return {"text": text, "document": document, "quality": quality, "review_required": bool(reasons),
            "review_reasons": reasons, "binary_assets": assets, "original_path": str(original_path),
            "bundle_dir": str(bundle), "structure_path": str(structure_path), "text_path": str(text_path),
            "figure_contents": []}
