"""Compare supplied PDF extraction against visible/native evidence.

These checks detect specific regressions, not a general OCR accuracy score.
All outputs go to the test directory; user originals are read-only.
"""
import argparse
import json
import re
from pathlib import Path

import pymupdf


def normalized(value):
    return re.sub(r"\s+", "", value)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("reports", nargs="+", type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    checks = []
    for path in args.reports:
        report = json.loads(path.read_text(encoding="utf-8"))
        result = report["result"]
        with pymupdf.open(report["source"]) as doc:
            pages = []
            for page, extracted in zip(doc, result["pages"]):
                native = page.get_text()
                text = extracted["searchText"]
                missing = [line for line in native.splitlines() if len(normalized(line)) >= 8 and normalized(line) not in normalized(text)]
                pages.append({"page": page.number + 1, "native_characters": len(native),
                              "replacement_characters": text.count("\ufffd"),
                              "missing_native_lines": missing,
                              "regions": len(extracted["regions"]), "requiresReview": extracted["requiresReview"]})
        figures = result["figures"]
        checks.append({"source": report["source"], "seconds": report["seconds"], "pages": pages,
                       "figures": [{"number": f["number"], "page": f.get("pageNumber"), "description": f["analysis"].get("description"), "storagePath": f["storagePath"]} for f in figures],
                       "requiresReview": result["requiresReview"],
                       "limitations": "Missing-line matching is whitespace-normalized and exact, not an accuracy percentage. Wording changes and OCR substitutions can also appear here. Visual inspection is required."})
    args.output.write_text(json.dumps(checks, ensure_ascii=False, indent=2), encoding="utf-8")
    for item in checks:
        print(json.dumps({"source": item["source"], "seconds": round(item["seconds"], 2),
                          "replacement_characters": sum(p["replacement_characters"] for p in item["pages"]),
                          "native_lines_not_matched": sum(len(p["missing_native_lines"]) for p in item["pages"]),
                          "requiresReview": item["requiresReview"]}, ensure_ascii=False))


if __name__ == "__main__":
    main()
