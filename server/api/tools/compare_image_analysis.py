"""Read-only, one-engine-at-a-time image benchmark; never ingests notice data.

Use the same --image/--filename/--context for both runs. Outputs preserve each
engine's full evidence, not an automatically selected or merged "winner".
Separate processes release OCR memory before the VLM run.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from extractors.image_analysis import analyze_image, image_mime


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--image", type=Path, required=True)
    parser.add_argument("--engine", choices=("vlm", "regions"), required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--filename", default="benchmark-image")
    parser.add_argument("--context", default="")
    args = parser.parse_args()
    # Fail before inference, and never overwrite existing reports/source files.
    with args.output.open("x", encoding="utf-8") as output:
        data = args.image.read_bytes()
        started = time.perf_counter()
        try:
            result = analyze_image(data, image_mime(data), args.filename, args.context, engine=args.engine)
        except Exception as error:
            result = {"status": "failed", "errorType": type(error).__name__, "searchText": ""}
        report = {
            "sourceSha256": hashlib.sha256(data).hexdigest(),
            "engine": args.engine,
            "elapsedSeconds": round(time.perf_counter() - started, 3),
            "filename": args.filename,
            "context": args.context,
            "result": result,
        }
        if args.engine == "vlm":
            from api.runtime_settings import load_settings
            settings = load_settings()["vlm"]
            report["provider"] = settings["provider"]
            report["model"] = settings["model"]
        json.dump(report, output, ensure_ascii=False, indent=2)
        print(json.dumps({"engine": args.engine, "seconds": report["elapsedSeconds"], "status": result["status"], "output": str(args.output)}, ensure_ascii=False))
    return 1 if result["status"] == "failed" else 0


if __name__ == "__main__":
    raise SystemExit(main())
