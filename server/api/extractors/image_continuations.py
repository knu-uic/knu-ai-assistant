from pathlib import Path
import hashlib,re
from PIL import Image
VISUAL_LABELS={"image","chart","diagram","photo","figure"}
IGNORED_LABELS={"header_image","footer_image","number","header","footer"}

def materialize_continuations(pages, *, source_digest=None, figure_offset=0):
    """Same continuation path for PDF pages and ordered HTML/file images."""
    if any(p.get("requiresReview") and not p.get("continuationSafe") for p in pages):
        return {"continuations":[],"figures":[],"derived_assets":[],"figure_contents":[]}
    digest = source_digest or hashlib.sha256("|".join(str(p.get("sourceDigest") or p.get("sourceImage")) for p in pages).encode()).hexdigest()
    groups = continuation_groups(pages)
    figures, assets, contents = [], [], []
    # Continuous objects keep their two original segments and a clearly
    # separated joined reference image. No generated replacement pictures.
    for group in groups:
        from extractors.pdf_continuations import _stitched_image
        first, second = [pages[p-1] for p in group["pageSpan"]]
        with Image.open(first["sourceImage"]) as a, Image.open(second["sourceImage"]) as b:
            raw = _stitched_image(a, b, group["segments"][0]["bboxNormalized"], group["segments"][1]["bboxNormalized"])
        number = figure_offset+len(figures)+1
        marker = f"[그림 {number} · {digest[:12]}]"
        sha = hashlib.sha256(raw).hexdigest()
        path = Path(first["sourceImage"]).parent / "images" / f"continued-{number:03d}-{sha[:12]}.png"
        path.write_bytes(raw)
        description = f"{group['pageSpan'][0]}–{group['pageSpan'][1]}번째 페이지/이미지에 이어지는 {group['kind']}. 원본 순서로 배열하며 구분선은 원본 경계입니다."
        review = bool(first.get("requiresReview") or second.get("requiresReview"))
        analysis = {"status": "partial" if review else "complete", "engine": "regions", "ocrText": group["text"], "description": description,
                    "requiresReview": review, "contextMatch": "supports", "searchText": "" if review else group["text"]+"\n"+description}
        figure = {"number": number, "marker": marker, "label": f"연속 {group['kind']}", "context": description,
                  "pageSpan": group["pageSpan"], "segments": group["segments"], "continuationEvidence": group["evidence"],
                  "storagePath": str(path), "analysis": analysis}
        figures.append(figure)
        assets.append({"kind": "attachment_document_image", "filename": path.name, "storage_path": str(path),
                       "mime_type": "image/png", "sha256": sha, "figure": figure, "analysis": analysis})
        group["text"] = marker+"\n"+group["text"]
        if not review:
            contents.append({"number": number, "filename": path.name, "text": group["text"]})
    return {"figures": figures, "derived_assets":assets, "figure_contents":contents,"continuations":groups}

def continuation_groups(pages):
    """Use geometry + line sequence/grid evidence, never page-wide shared words."""
    from extractors.pdf_continuations import _line_numbers, _shared_identifiers, _vertical_signature, _matching_verticals
    groups = []
    for index in range(len(pages)-1):
        left, right = pages[index:index+2]
        bottom = [r for r in left.get("regions", []) if r["label"] not in IGNORED_LABELS and r["bbox"][3] >= left["height"]*.76]
        top = [r for r in right.get("regions", []) if r["label"] not in IGNORED_LABELS and r["bbox"][1] <= right["height"]*.24]
        if not bottom or not top:
            continue
        a, b = max(bottom, key=lambda r:r["bbox"][3]), min(top, key=lambda r:r["bbox"][1])
        abox = [v/(left["width"] if i%2==0 else left["height"]) for i,v in enumerate(a["bbox"])]
        bbox = [v/(right["width"] if i%2==0 else right["height"]) for i,v in enumerate(b["bbox"])]
        aw, bw = abox[2]-abox[0], bbox[2]-bbox[0]
        overlap = max(0,min(abox[2],bbox[2])-max(abox[0],bbox[0]))/max(.001,min(aw,bw))
        if overlap < .72 or not .72 <= aw/max(.001,bw) <= 1.38:
            continue
        ltext, rtext = a["text"], b["text"]
        shared = _shared_identifiers(ltext, rtext)
        lnums, rnums = _line_numbers(ltext), _line_numbers(rtext)
        sequence = bool(len(lnums)>=2 and len(rnums)>=2 and lnums[-1]+1 == rnums[0] and shared)
        grid = 0
        pixel_overlap = 0
        headers = []
        if a["label"] == b["label"] == "table":
            from bs4 import BeautifulSoup
            def table_headers(text):
                row = BeautifulSoup(text,"html.parser").find("tr")
                return {re.sub(r"\s+","",cell.get_text()) for cell in row.find_all(["td","th"])
                        if 2 <= len(re.sub(r"\s+","",cell.get_text())) <= 80} if row else set()
            headers = sorted(table_headers(ltext) & table_headers(rtext))
            with Image.open(left["sourceImage"]) as first, Image.open(right["sourceImage"]) as second:
                grid = _matching_verticals(_vertical_signature(first, tuple(a["bbox"])), _vertical_signature(second, tuple(b["bbox"])))
        if a["label"] in VISUAL_LABELS and b["label"] in VISUAL_LABELS:
            with Image.open(left["sourceImage"]) as first, Image.open(right["sourceImage"]) as second:
                pixel_overlap = _visual_overlap(first.crop(a["bbox"]), second.crop(b["bbox"]))
        if not sequence and not (grid >= 3 and (len(shared)>=3 or len(headers)>=2)) and not pixel_overlap:
            continue
        kind = "코드" if sequence else "그림" if pixel_overlap else "표"
        if pixel_overlap:
            ltext = a.get("figureSearchText", ltext)
            rtext = b.get("figureSearchText", rtext)
        groups.append({"pageSpan": [index+1,index+2], "kind": kind,
                       "evidence": {"sharedIdentifiers":shared,"sequentialLineNumbers":sequence,"matchingVerticalRules":grid,
                                    "sharedTableHeaders":headers,"matchingPixelRowsAt384px":pixel_overlap,"horizontalOverlapRatio":round(overlap,4)},
                       "segments": [{"pageNumber": index+1,"bboxNormalized":abox,"sourceImage":left["sourceImage"],"sourceName":left.get("sourceName")},
                                    {"pageNumber": index+2,"bboxNormalized":bbox,"sourceImage":right["sourceImage"],"sourceName":right.get("sourceName")}],
                       "text": f"[연속 {kind}: {index+1}–{index+2}페이지, 원본 순서 유지]\n{ltext}\n{rtext}"})
    return groups

def _visual_overlap(first, second):
    """Conservative overlap evidence for cut photographs, excluding blank edges.

    No overlap/no sequence is ambiguous: keep the ordered originals separate,
    never invent an automatic continuation based on similar subject matter.
    """
    import numpy as np
    width = 384
    a = np.asarray(first.resize((width, max(1,round(first.height*width/first.width)))).convert("RGB"), dtype=float)
    b = np.asarray(second.resize((width, max(1,round(second.height*width/second.width)))).convert("RGB"), dtype=float)
    upper = min(len(a),len(b),round(min(len(a),len(b))*.4))
    for rows in range(upper,23,-1):
        tail, head = a[-rows:], b[:rows]
        if tail.std() < 20 or head.std() < 20:
            continue
        if np.mean(np.abs(tail-head)) < 1 and np.mean(np.max(np.abs(tail-head),axis=2)<4) > .98:
            return rows
    return 0
