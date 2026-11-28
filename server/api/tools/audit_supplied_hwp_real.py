"""Audit completed supplied HWP extraction, without changing product logic."""
import argparse
import json
import re
from pathlib import Path


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("report", type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    report = json.loads(args.report.read_text(encoding="utf-8"))
    meta = report["meta"]
    parents = [a for a in meta["derived_assets"] if a["kind"] in {"attachment_hwp_image", "attachment_hwp_binary"}]
    mismatches = []
    failures = []
    for asset in parents:
        match = re.match(r"BIN([0-9A-F]+)", asset["filename"], re.I)
        expected = int(match[1], 16) if match else None
        if expected != asset.get("binaryId"):
            mismatches.append({"filename": asset["filename"], "expected_binary_id": expected, "actual_binary_id": asset.get("binaryId"),
                               "matched_figure": asset.get("figure")})
        analysis = asset.get("analysis") or {}
        if analysis.get("requiresReview"):
            failures.append({"filename": asset["filename"], "sha256": asset.get("sha256"),
                             "errors": analysis.get("errors") or [analysis.get("error") or analysis.get("reviewReason")],
                             "status": analysis.get("status")})
    result = {"source": report["source"], "seconds": report["seconds"], "quality": meta.get("quality"),
              "document_review_required": meta.get("review_required"), "binary_assets": len(parents),
              "binary_id_mismatches": mismatches, "failed_image_references": failures,
              "unique_failed_images": len({a["sha256"] for a in failures}),
              "failure_not_propagated_to_document": bool(failures) and not meta.get("review_required"),
              "text_characters": len(report["text"]),
              "limitations": "Native parser agreement/table-coordinate validity is not a ground-truth semantic accuracy score."}
    args.output.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps({key: value for key, value in result.items() if key not in {"binary_id_mismatches", "failed_image_references", "quality"}}, ensure_ascii=False))
    print(json.dumps({"binary_id_mismatches": len(mismatches), "failed_image_references": len(failures), "quality": result["quality"]}, ensure_ascii=False))


if __name__ == "__main__":
    main()
