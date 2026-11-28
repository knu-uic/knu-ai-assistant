"""Map figure references in retrieved text to renderable notice images."""
from __future__ import annotations

from typing import Any
import copy
import json
import re


FIGURE_POLICY = (
    "Tool-result related_images are available image evidence. Select only images relevant to the question. "
    "Insert each selected image's exact [그림:asset_id] reference at the relevant point; the server renders it. "
    "Do not invent image URLs or attach every image. Reconfirm images from earlier turns with current tools."
)


def figure_evidence(value: Any, allowed: dict[int, dict]) -> Any:
    """Register current-turn assets; keep URLs out of model-visible evidence."""
    def visit(item, key=""):
        if isinstance(item, str) and key == "text":
            try:
                return json.dumps(visit(json.loads(item)), ensure_ascii=False)
            except (ValueError, TypeError):
                return item
        if isinstance(item, list):
            if key == "related_images":
                visible = []
                for image in item:
                    if not isinstance(image, dict):
                        continue
                    asset_id = image.get("asset_id")
                    if isinstance(asset_id, bool) or not isinstance(asset_id, int) or asset_id <= 0:
                        continue
                    safe = copy.deepcopy(image)
                    safe["reference"] = f"[그림:{asset_id}]"
                    safe["url"] = f"/api/notice-assets/{asset_id}/content"
                    allowed[asset_id] = {**allowed.get(asset_id, {}), **safe}
                    visible.append({k: v for k, v in safe.items() if k != "url"})
                return visible
            return [visit(child, key) for child in item]
        if isinstance(item, dict):
            result = {k: visit(v, k) for k, v in item.items()}
            if isinstance(item.get("blocks"), list) and isinstance(item.get("text"), str):
                # Page text already contains the extracted blocks in order.
                # Keep visual regions/generated descriptions, not a second copy
                # of every paragraph, table and parser character offset.
                regions, extra_text, seen = [], [], set()
                extracted = "\n".join(block["text"] for block in item["blocks"]
                                      if isinstance(block, dict) and block.get("origin") == "extracted"
                                      and isinstance(block.get("text"), str))
                duplicated = item["text"] == extracted
                for block in item["blocks"]:
                    if not isinstance(block, dict):
                        continue
                    marker = block.get("figure_marker")
                    bbox = block.get("bbox")
                    if marker and bbox:
                        identity = json.dumps([marker, bbox], sort_keys=True)
                        if identity not in seen:
                            regions.append({"figure_marker": marker, "bbox": bbox,
                                            "bbox_unit": block.get("bbox_unit")})
                            seen.add(identity)
                    if block.get("origin") == "generated" and block.get("text"):
                        regions.append({"figure_marker": marker, "description": block["text"]})
                    elif not duplicated and block.get("text"):
                        extra_text.append({"order": block.get("order"), "kind": block.get("kind"),
                                           "origin": block.get("origin"), "text": block["text"]})
                result.pop("blocks", None)
                if regions:
                    result["visual_regions"] = regions
                if extra_text:
                    result["extra_text_blocks"] = extra_text
            return result
        return item
    result=visit(value)
    by_hash={str(image.get('sha256')):aid for aid,image in allowed.items()
             if re.fullmatch(r'[a-f0-9]{64}',str(image.get('sha256') or ''))}
    def bind(item,key=''):
        if isinstance(item,list):return [bind(child,key) for child in item]
        if isinstance(item,dict):return {name:bind(child,name) for name,child in item.items()}
        if not isinstance(item,str) or key not in {'text','content'}:return item
        def figure(match):
            sha=re.search(r'data-image-sha256\s*=\s*[\"\']([a-f0-9]{64})[\"\']',match.group())
            aid=by_hash.get(sha[1]) if sha else None
            return f'<figure>[그림:{aid}]' if aid else match.group()
        return re.sub(r'<figure\b[^>]*>',figure,item)
    return bind(result)


def related_figures(figures: Any, text: str) -> list[dict]:
    if not isinstance(figures, list):
        return []
    result = []
    for raw in figures:
        if not isinstance(raw, dict):
            continue
        try:
            number, asset_id = int(raw.get('number')), int(raw.get('asset_id'))
        except (TypeError, ValueError):
            continue
        if asset_id <= 0:
            continue
        marker = str(raw.get('marker') or f'[그림 {number}]')
        digest = str(raw.get('sha256') or '')
        matched = marker in (text or '') or f'[그림:{asset_id}]' in (text or '')
        if re.fullmatch('[a-f0-9]{64}', digest):
            matched = matched or bool(re.search(r'data-image-sha256\s*=\s*[\"\']'+digest+r'[\"\']',text or ''))
        if not matched:
            continue
        result.append({'asset_id':asset_id, 'reference':f'[그림:{asset_id}]','number':number,
                       'label':raw.get('label') or f'그림 {number}', 'filename':raw.get('filename'),
                       'description':raw.get('description'), 'context':raw.get('context'),
                       'page_number':raw.get('page_number'), 'page_span':raw.get('page_span'),
                       'slide_number':raw.get('slide_number'),
                       'url':raw.get('url') or f'/api/notice-assets/{asset_id}/content'})
    return result


def collect_related_figures(*groups: list[dict]) -> list[dict]:
    result, seen = [], set()
    for group in groups:
        for figure in group or []:
            aid = figure.get('asset_id')
            if isinstance(aid, bool) or not isinstance(aid, int) or aid in seen:
                continue
            seen.add(aid);result.append(figure)
    return result


def render_figure_tokens(text: str, allowed: dict[int, dict]) -> str:
    """Render only verified current-turn references, once per image."""
    text = re.sub(r'!\[[^\]\n]*\]\([^\s)]+\)', '', text)
    standalone = {int(match[1]) for match in re.finditer(r'(?m)^[ \t]*\[그림:(\d+)\][ \t]*$',text)}
    seen = set()
    def replace(match):
        aid = int(match[1]);image = allowed.get(aid)
        if image is None:
            return ''
        line_start=text.rfind('\n',0,match.start())+1
        line_end=text.find('\n',match.end());line_end=len(text) if line_end<0 else line_end
        label=f"그림 {image.get('number') or aid}"
        if (aid in standalone and text[line_start:line_end].strip()!=match.group()) or aid in seen:
            return label
        seen.add(aid)
        alt=str(image.get('description') or image.get('label') or label).replace(']','').replace('[','').replace('\n',' ')
        return f'![{alt}](/api/notice-assets/{aid}/content)'
    return re.sub(r'\[그림\s*:\s*(\d{1,20})\]',replace,text)
