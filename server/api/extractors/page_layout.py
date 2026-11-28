"""MinerU layout coordinates, without OCR or table transcription.

Only the active composed page is decoded. Native text positions come from the
PDF renderer, not a language model, and remain optional for scanned inputs.
"""
from __future__ import annotations

import math
import re
import unicodedata

MODEL = "MinerU2.5-Pro-2605-1.2B"
VERSION = 2
VISUAL_LABELS = {"image", "chart"}


def detect(image):
    """Reuse MinerU layout coordinates; no independent Paddle model."""
    from api.document_model import extract
    result=extract(image,layout_only=True)
    boxes=[{'label':'image' if b['type'] in {'image','image_block'} else b['type'],
            'coordinate':[v*(image.width if i%2==0 else image.height) for i,v in enumerate(b['bbox'])]}
           for b in result['blocks']]
    return {'model':MODEL,'version':VERSION,'regions':normalize(boxes,image.size)}


def normalize(boxes, size):
    width, height = size
    regions = []
    for index, box in enumerate(boxes):
        if box.get("label") not in VISUAL_LABELS:
            continue
        coords = box.get("coordinate")
        if not isinstance(coords, (list, tuple)) or len(coords) != 4:
            raise ValueError("그림 영역의 좌표 형식이 올바르지 않습니다.")
        coords = [float(v) for v in coords]
        if not all(math.isfinite(v) for v in coords):
            raise ValueError("그림 영역 좌표가 유한한 값이 아닙니다.")
        x1, y1, x2, y2 = coords
        # Clamp only to the actual canvas. Never expand or invent a crop box.
        pixels = [max(0, min(width, round(x1))), max(0, min(height, round(y1))),
                  max(0, min(width, round(x2))), max(0, min(height, round(y2)))]
        if pixels[0] >= pixels[2] or pixels[1] >= pixels[3]:
            raise ValueError("그림 영역 좌표가 비어 있습니다.")
        regions.append({"id": f"r{index}", "label": box["label"],
                        "bboxPixels": pixels, "detectorCoordinates": coords,
                        "bboxNormalized": [pixels[i] / (width if i % 2 == 0 else height) for i in range(4)]})
    return regions


def native_lines(page, size):
    """Map real PDF line rectangles into the same rotated raster canvas."""
    import pymupdf
    width, height = size
    lines = []
    for block in page.get_text("dict")["blocks"]:
        if block["type"] != 0:
            continue
        for line in block["lines"]:
            text = "".join(span["text"] for span in line["spans"])
            if not text.strip():
                continue
            rect = pymupdf.Rect(line["bbox"]) * page.rotation_matrix
            lines.append({"text": text, "bboxPixels": [rect.x0 * width / page.rect.width,
                rect.y0 * height / page.rect.height, rect.x1 * width / page.rect.width,
                rect.y1 * height / page.rect.height]})
    return lines


def intersects(a, b):
    return min(a[2], b[2]) > max(a[0], b[0]) and min(a[3], b[3]) > max(a[1], b[1])


def contained_lines(region, lines):
    """Only native lines wholly inside a detected box are unambiguous here."""
    x1, y1, x2, y2 = region["bboxPixels"]
    return [line for line in lines if str(line.get("text") or "").strip()
            and x1 <= line["bboxPixels"][0] < line["bboxPixels"][2] <= x2
            and y1 <= line["bboxPixels"][1] < line["bboxPixels"][3] <= y2]


def located_reference(lines, regions):
    """Keep native file order; annotate consecutive runs with their location."""
    groups = []
    for line in lines:
        owners = [r["id"] for r in regions if intersects(line["bboxPixels"], r["bboxPixels"])]
        label = f"영역 {owners[0]} 안" if len(owners) == 1 else "영역 경계에 걸친 원문" if owners else "그림 영역 밖 본문"
        if not groups or groups[-1][0] != label:
            groups.append((label, []))
        groups[-1][1].append(line["text"])
    return "\n\n".join(f"[{label}]\n" + "\n".join(text) for label, text in groups)


def literal(value):
    normalized = unicodedata.normalize("NFKC", value).translate(str.maketrans({
        "“": '"', "”": '"', "„": '"', "‟": '"', "‘": "'", "’": "'"}))
    return re.sub(r"[\s*`_#]", "", normalized)


def boundary_errors(figure_text, region, lines):
    """Reject exact native phrases proven outside this region.

    Intersecting lines and repeated phrases also present inside are ambiguous;
    they are never relocated or labelled an error based on a guessed position.
    """
    inside = literal("\n".join(l["text"] for l in lines if intersects(l["bboxPixels"], region["bboxPixels"])))
    output = literal(figure_text)
    errors = []
    for line in lines:
        if intersects(line["bboxPixels"], region["bboxPixels"]):
            continue
        phrase = literal(line["text"])
        if phrase and not re.fullmatch(r"[\W\d]+", phrase) and phrase in output and phrase not in inside:
            errors.append(line["text"])
    return list(dict.fromkeys(errors))
