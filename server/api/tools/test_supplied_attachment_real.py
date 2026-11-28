"""Run the real attachment adapter against a local fixture, never a live crawl.

Only the download transport is replaced; parsing, OCR, VLM and progress paths
are the same as notice attachments. Originals/settings/production DB untouched.
"""
import argparse
import json
import time
from pathlib import Path
from unittest.mock import patch


def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("source",type=Path)
    parser.add_argument("--output",type=Path,required=True)
    args=parser.parse_args()
    args.output.mkdir(parents=True,exist_ok=True)
    from extractors import attachments
    last={}
    def progress(event):
        for step in event.get("substeps") or []:
            signature=(step.get("status"),step.get("completed"),step.get("total"))
            if last.get(step["key"])!=signature:
                last[step["key"]]=signature
                print(json.dumps({"elapsed":round(time.monotonic()-started,1),"step":step},ensure_ascii=False),flush=True)
    started=time.monotonic()
    raw=args.source.read_bytes()
    with patch.object(attachments,"_download",return_value=raw):
        text,meta=attachments.attachment_to_text({"filename":args.source.name,"download_url":"https://example.test/local-acceptance"},
                                               object(),include_xlsx=True,progress_callback=progress)
    assets=meta.get("derived_assets") or []
    analyzed=[a for a in assets if a.get("analysis")]
    failed=[{"filename":a.get("filename"),"analysis":a["analysis"]} for a in analyzed if a["analysis"].get("requiresReview")]
    report={"source":str(args.source),"bytes":len(raw),"seconds":time.monotonic()-started,"text":text,
            "meta":{key:value for key,value in meta.items() if key!="raw_bytes"},
            "summary":{"derived_assets":len(assets),"analyzed_assets":len(analyzed),"review_assets":len(failed),
                       "figure_contents":len(meta.get("figure_contents") or []),"review_required":meta.get("review_required",False),
                       "review_reason":meta.get("review_reason"),"quality":meta.get("quality")}}
    (args.output/"attachment.json").write_text(json.dumps(report,ensure_ascii=False,indent=2),encoding="utf-8")
    print(json.dumps({"seconds":round(report["seconds"],2),**report["summary"]},ensure_ascii=False),flush=True)


if __name__=="__main__":main()
