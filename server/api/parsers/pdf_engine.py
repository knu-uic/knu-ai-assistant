"""PDF content extraction shared by the KNU and Codmes adapters.

Native PDFs retain direct extraction; raster pages use pinned MinerU Pro.
Picture coordinates and source pixels are preserved for answer-time inspection.
"""
from __future__ import annotations

import json
from html import escape
from html.parser import HTMLParser
from threading import RLock
from time import monotonic

VERSION = 3
ENGINE = "native-mineru"
OCR_DPI = 300
_LOCK = RLock()


class _PlainText(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.parts = []

    def handle_data(self, data):
        self.parts.append(data)

    def handle_endtag(self, tag):
        if tag in {"td", "th", "tr", "table", "ocr"}:
            self.parts.append("\n")


def plain_text(markup):
    parser = _PlainText()
    parser.feed(markup)
    return "\n".join(line.strip() for line in "".join(parser.parts).splitlines() if line.strip())


def _runtime():
    from importlib import import_module
    return import_module((__package__ + '.' if __package__ else '') + 'mineru_runtime')


def identity():
    from importlib.metadata import version
    runtime = _runtime()
    return {"engine": ENGINE, "version": VERSION, "pymupdf": version("pymupdf"),
            "pymupdf4llm": version("pymupdf4llm"), "layout": version("pymupdf-layout"),
            "ocr": runtime.MODEL_ID, "ocr_revision": runtime.MODEL_REVISION, "ocr_runtime_version": runtime.VERSION, "dpi": OCR_DPI}


def _text(box):
    lines = []
    for line in box.get("textlines") or []:
        parts, previous = [], None
        for span in line.get("spans", []):
            value = span.get("text", "")
            if 'wingdings' in span.get('font','').lower():
                # Known font-encoded list glyphs are symbols, not broken prose.
                value=value.translate({0xF06E:0x25A0,0xF09F:0x2022})
            if previous and parts and not parts[-1].endswith(" ") and not value.startswith(" "):
                gap = span["bbox"][0] - previous["bbox"][2]
                if gap > min(span.get("size", 10), previous.get("size", 10)) * .2:
                    parts.append(" ")
            parts.append(value)
            previous = span
        lines.append("".join(parts))
    return "\n".join(lines).strip()


def _bbox(box):
    return [float(box[key]) for key in ("x0", "y0", "x1", "y1")]


def _overlap(a, b):
    area = max(0, min(a[2], b[2]) - max(a[0], b[0])) * max(0, min(a[3], b[3]) - max(a[1], b[1]))
    return area / max(1, (a[2] - a[0]) * (a[3] - a[1]))


def _table(markup, bounds):
    """Map real HTML spans to grid indices; never invent cell pixel rectangles."""
    from bs4 import BeautifulSoup
    soup=BeautifulSoup(markup,'html.parser')
    tables=soup.find_all('table',recursive=False)
    if len(tables)!=1 or tables[0].find('table'):
        raise ValueError('MinerU 표가 단일 HTML table이 아닙니다.')
    table=tables[0];rows=table.find_all('tr');occupied={};cells=[]
    for r,row in enumerate(rows):
        column=0
        for cell in row.find_all(['td','th'],recursive=False):
            rs=int(cell.get('rowspan',1));cs=int(cell.get('colspan',1))
            if not 1<=rs<=len(rows)-r or not 1<=cs<=1000:raise ValueError('표 병합 범위가 유효하지 않습니다.')
            while (r,column) in occupied:column+=1
            text=cell.get_text(' ',strip=True)
            cells.append({'row':r,'column':column,'rowspan':rs,'colspan':cs,'text':text})
            for rr in range(r,r+rs):
                for cc in range(column,column+cs):
                    if (rr,cc) in occupied:raise ValueError('표 병합 셀이 겹칩니다.')
                    occupied[rr,cc]=text if (rr,cc)==(r,column) else None
            column+=cs
    width=max((c+1 for r,c in occupied),default=0)
    if not rows or not cells:raise ValueError('MinerU 표 셀이 비어 있습니다.')
    return {'kind':'table','bbox':bounds,'html':str(table),'text':plain_text(str(table)),
        'rows':len(rows),'cols':width,'cells':cells,'coordinate_basis':'model_table_grid',
        'extract':[[occupied.get((r,c)) for c in range(width)] for r in range(len(rows))],
        'ocr_applied':True}


def _native_table(page,table):
    """Preserve merged cells from real PDF vector rectangles before ML layout."""
    rects=sorted(set(tuple(round(v,3) for v in cell) for cell in table.cells if cell))
    xs=sorted({v for box in rects for v in (box[0],box[2])})
    ys=sorted({v for box in rects for v in (box[1],box[3])})
    # Inconsistent vector geometry is not a license to invent a grid.
    if len(xs)-1!=table.col_count or len(ys)-1!=table.row_count:return None
    textpage=page.get_textpage();rows=[[] for _ in range(table.row_count)]
    geometry=[]
    for x0,y0,x1,y1 in rects:
        r,c=ys.index(y0),xs.index(x0);rs,cs=ys.index(y1)-r,xs.index(x1)-c
        # Textbox reading preserves punctuation order. Table.extract() can
        # move comma glyphs to the end of a line when sorting PDF words.
        text=page.get_textbox((x0,y0,x1,y1),textpage=textpage)
        header=table.header
        tag='th' if not header.external and header.bbox[1]-.1<=y0 and y1<=header.bbox[3]+.1 else 'td'
        attrs=(f' rowspan="{rs}"' if rs>1 else '')+(f' colspan="{cs}"' if cs>1 else '')
        rows[r].append((c,f'<{tag}{attrs}>'+escape(text,quote=False)+f'</{tag}>'))
        geometry.append({'row':r,'column':c,'rowspan':rs,'colspan':cs,'bbox':[x0,y0,x1,y1]})
    markup='<table>'+''.join('<tr>'+''.join(value for c,value in sorted(row))+'</tr>' for row in rows)+'</table>'
    result=_table(markup,list(table.bbox))
    result.update(ocr_applied=False,coordinate_basis='pdf_vector_geometry',native_cells=geometry)
    return result


def _exclude_pictures(pictures,tables,width,height,errors):
    for picture in pictures:
        if any(_overlap(picture['bbox'],t['bbox'])>.1 or _overlap(t['bbox'],picture['bbox'])>.5 for t in tables):
            picture['excluded']='overlaps_table'
        elif (picture['bbox'][2]-picture['bbox'][0])*(picture['bbox'][3]-picture['bbox'][1])>=width*height*.8:
            picture['excluded']='page_sized_picture_requires_review'
            errors.append('A page-sized picture cannot be sent to the figure VLM.')


def _extract_mineru_page(document,index,*,recognizer=None):
    import math
    from PIL import Image
    from parsers.mineru_layout import list_blocks, text_structure
    page=document[index];width,height=page.rect.width,page.rect.height
    scale=min(OCR_DPI/72,math.sqrt(24_000_000/max(1,width*height)))
    import pymupdf
    pixmap=page.get_pixmap(matrix=pymupdf.Matrix(scale,scale),alpha=False)
    image=Image.frombytes('RGB',(pixmap.width,pixmap.height),pixmap.samples)
    result=(recognizer or _runtime().extract)(image)
    blocks=[];tables=[];pictures=[];errors=[]
    for raw in list_blocks(result['blocks']):
        bounds=[float(v)*(width if i%2==0 else height) for i,v in enumerate(raw['bbox'])]
        if not all(math.isfinite(v) for v in bounds) or not(0<=bounds[0]<bounds[2]<=width and 0<=bounds[1]<bounds[3]<=height):
            raise ValueError('MinerU 영역 좌표가 유효하지 않습니다.')
        kind=raw['type'];text=raw.get('content') or ''
        # Official layout output includes non-transcribed container records;
        # their child text records carry the actual list/equation contents.
        if kind in {'list','equation_block'} and not text.strip():
            children=[b for b in result['blocks'] if b is not raw and b.get('content')
                and raw['bbox'][0]<=b['bbox'][0] and raw['bbox'][1]<=b['bbox'][1]
                and raw['bbox'][2]>=b['bbox'][2] and raw['bbox'][3]>=b['bbox'][3]]
            if children:continue
        if kind=='table':
            item=_table(text,bounds);tables.append(item)
        elif kind in {'image','chart','image_block'}:
            item={'kind':'picture','bbox':bounds,'text':'','position':len(blocks)};pictures.append(item)
        elif text.strip():
            item={'kind':'text','role':kind,'bbox':bounds,'text':text,
                  'html':'<ocr>\n'+escape(text,quote=False)+'\n</ocr>',**text_structure(raw)}
        else:
            errors.append(f'Empty MinerU {kind} region.');continue
        blocks.append(item)
    _exclude_pictures(pictures,tables,width,height,errors)
    if tables:errors.append('OCR table requires source review before acceptance.')
    if any('\ufffd' in b.get('text','') or any(0xE000<=ord(c)<=0xF8FF for c in b.get('text','')) for b in blocks):
        errors.append('MinerU text contains unreadable characters.')
    if not blocks:errors.append('MinerU did not resolve this nonblank page.')
    return {'page_number':index+1,'width':width,'height':height,'blocks':blocks,'tables':tables,
        'pictures':pictures,'errors':errors,'ocr_lines':[],'blank':False,'engine':'mineru-pro',
        'extraction_method':'mineru_ocr','metrics':{'ocr_calls':1,'vlm_calls':0,
            'ocr_seconds':result['metrics']['seconds'],**result['metrics'],'render_dpi':scale*72}}


def extract_page(document, index, *, force_ocr=False, recognizer=None, allow_ocr=True):
    """Read a private page copy so OCR and derotation never edit the source PDF."""
    import pymupdf

    started = monotonic()
    metrics = {"ocr_calls": 0, "ocr_seconds": 0.0, "vlm_calls": 0}
    errors = []
    with _LOCK, pymupdf.open() as working:
        working.insert_pdf(document, from_page=index, to_page=index)
        page = working[0]
        blank = not page.get_text().strip() and not page.get_bboxlog()

        if blank:
            return {"page_number": index + 1, "width": page.rect.width, "height": page.rect.height,
                    "blocks": [], "tables": [], "pictures": [], "errors": [], "blank": True,
                    "metrics": {**metrics, "seconds": monotonic() - started}, "engine": ENGINE}
        if force_ocr:
            if not allow_ocr:
                return {"page_number":index+1,"width":page.rect.width,"height":page.rect.height,
                        "blocks":[],"tables":[],"pictures":[],"errors":[],"blank":False,
                        "metrics":{**metrics,"seconds":monotonic()-started},"engine":"source_only",
                        "extraction_method":"ocr_disabled","ocr_skipped":True}
            return _extract_mineru_page(document, index, recognizer=recognizer)
        # Raster OCR does not need the native layout engine. Also disable its
        # ONNX event uploader before creating sessions: older macOS wheels can
        # race the uploader's shutdown mutex during short-lived extraction.
        import onnxruntime
        onnxruntime.disable_telemetry_events()
        import pymupdf4llm
        from pymupdf4llm.ocr import OCRMode
        payload = json.loads(pymupdf4llm.to_json(
            working, pages=[0], table_output="html", write_images=False, embed_images=False,
            use_ocr=OCRMode.NEVER, show_progress=False))
        parsed = payload["pages"][0]
        try:native_tables=page.find_tables().tables
        except Exception:native_tables=[]
        blocks, tables, pictures = [], [], []
        for box in parsed["boxes"]:
            kind, bounds = box["boxclass"], _bbox(box)
            if kind == "picture":
                item = {"kind": "picture", "bbox": bounds, "text": _text(box), "position": len(blocks)}
                pictures.append(item)
                blocks.append(item)
            elif kind == "table":
                table = box.get("table") or {}
                markup = table.get("html") or ""
                if not markup:
                    errors.append("Detected table has no HTML cell structure.")
                    continue
                item = {"kind": "table", "bbox": bounds, "html": markup, "text": plain_text(markup),
                        "rows": table.get("row_count"), "cols": table.get("col_count"),
                        "cells": table.get("cells"), "extract": table.get("extract")}
                item["ocr_applied"] = False
                matches=[t for t in native_tables if _overlap(t.bbox,bounds)>.7 or _overlap(bounds,t.bbox)>.7]
                if len(matches)==1:
                    native=_native_table(page,matches[0])
                    if native:item=native
                tables.append(item)
                blocks.append(item)
            else:
                text = _text(box)
                if text:
                    blocks.append({"kind": "text", "role": kind, "bbox": bounds, "text": text,
                                   "html": "<ocr>\n" + escape(text, quote=False) + "\n</ocr>"})
        _exclude_pictures(pictures,tables,parsed["width"],parsed["height"],errors)
        extracted = "\n".join(block.get("text", "") for block in blocks if block["kind"] != "picture")
        if not extracted.strip() and not pictures:
            recovered = page.get_text().strip()
            if recovered and not force_ocr:
                blocks.append({"kind":"text", "role":"unassigned_native_text", "bbox":list(page.rect),
                               "text":recovered, "html":"<ocr>\n"+escape(recovered,quote=False)+"\n</ocr>"})
                extracted = recovered
            errors.append("Layout did not resolve this nonblank page; native text was retained where available.")
        needs_ocr = any(ch == "\ufffd" or ord(ch) < 32 and ch not in "\n\t\r" or
               0xE000 <= ord(ch) <= 0xF8FF for ch in extracted)
        if needs_ocr and allow_ocr:
            return _extract_mineru_page(document, index, recognizer=recognizer)
        return {"page_number": index + 1, "width": parsed["width"], "height": parsed["height"],
                "blocks": blocks, "tables": tables, "pictures": pictures, "errors": errors,
                "ocr_lines": [],
                "blank": False, "metrics": {**metrics, "seconds": monotonic() - started},
                "engine": "pymupdf4llm", "extraction_method": "pdf_native", "ocr_skipped":needs_ocr and not allow_ocr}
