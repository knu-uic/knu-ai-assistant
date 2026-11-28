"""Repair old attachment totals without rendering, VLM calls, or re-embedding.

Run as: python -m tools.backfill_attachment_pagination --apply --include-native
DATABASE_URL selects the database; default mode inspects without writing.
"""
from __future__ import annotations

import argparse
import json


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apply", action="store_true")
    parser.add_argument("--include-native", action="store_true", help="Use shared LibreOffice/rhwp readers for missing PPT/HWP/HWPX totals")
    parser.add_argument("--notice-id", type=int)
    args = parser.parse_args()
    from db.attachment_sources import SOURCE_KINDS, refresh_pagination
    from db.pool import sync_pool
    with sync_pool.connection() as conn:
        rows = conn.execute("""SELECT a.asset_id FROM content_asset a JOIN content n USING(content_id)
            WHERE n.content_type IN ('notice','academic') AND a.kind=ANY(%s)
              AND (%s::bigint IS NULL OR a.content_id=%s)
            ORDER BY a.asset_id""", (sorted(SOURCE_KINDS), args.notice_id, args.notice_id)).fetchall()
    summary = {"checked": 0, "changed": 0, "known": 0, "unknown": 0, "not_applicable": 0, "failed": 0, "apply": args.apply}
    for (asset_id,) in rows:
        try:
            result = refresh_pagination(asset_id, apply=args.apply, native=args.include_native)
            summary["checked"] += 1
            summary["changed"] += int(result["changed"])
            summary[result["count_status"]] += 1
        except Exception as error:
            summary["failed"] += 1
            result = {"attachment_id": asset_id, "error": str(error)}
        print(json.dumps(result, ensure_ascii=False), flush=True)
    print(json.dumps({"summary": summary}, ensure_ascii=False))
    if summary["failed"]:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
