"""Ingestion preserves source pixels; answer-time crops cannot alter originals."""
import base64
import hashlib
import io
from urllib.parse import urlsplit

import pytest
from fastapi.testclient import TestClient
from PIL import Image, ImageChops, ImageDraw
from extractors.page_crop import crop
from office_engine.raster import read,preserve

def png():
 output=io.BytesIO();Image.new('RGB',(200,100),'blue').save(output,'PNG');return output.getvalue()

def test_crop_validates_pixels_and_coordinate_contract():
 raw=png();sha=hashlib.sha256(raw).hexdigest();part,metadata=crop(raw,[.1,.2,.8,.9],sha)
 assert Image.open(io.BytesIO(part)).size==(140,70)
 assert metadata['bbox_pixels']==[20,20,160,90]
 for box in [[0,0,1,2],[.5,0,.1,1],[0,0,float('nan'),1],[False,0,1,1],[0,0,0,1]]:
  with pytest.raises(ValueError):crop(raw,box,sha)
 with pytest.raises(ValueError):crop(raw,[0,0,1,1],'0'*64)

def test_raster_tables_and_source_figures_never_acquire_semantic_captions(tmp_path):
 from office_engine.blocks import render
 from parsers.pdf_engine import _table
 data=png();calls=[]
 def recognize(image):
  calls.append(image.size)
  return {'blocks':[{'type':'text','content':'원문','bbox':[0,0,.4,.2]},
   {'type':'table','content':'<table><tr><td rowspan="2">학년</td><td>3</td></tr><tr><td>4</td></tr></table>','bbox':[0,.2,.5,1]},
   {'type':'image','content':'THIS CAPTION MUST NOT ENTER SEARCH','bbox':[.5,0,1,1]}]}
 result=read(data,'scan.png',tmp_path,recognize,_table)
 assert calls==[(200,100)];assert 'rowspan="2"' in render(result['document'])
 assert '학년; 3' in result['searchText'] and '학년; 4' in result['searchText']
 assert 'THIS CAPTION' not in result['searchText'];assert len(result['derived_assets'])==1
 assert not result['figures'][0]['analysis'].get('description')
 assert preserve(data)['searchText']==''

def test_crop_tool_saves_real_bytes_without_replacing_source(database, monkeypatch):
    from api.main import app
    from db import documents, page_crops
    monkeypatch.setattr(page_crops, "sync_pool", documents.sync_pool)
    _, _, content_id, _ = database
    original = Image.new("RGB", (200, 100), "blue")
    ImageDraw.Draw(original).rectangle((20, 20, 90, 58), fill="yellow")
    output = io.BytesIO()
    original.save(output, "PNG")
    raw = output.getvalue()
    documents.insert_assets(content_id, [{
        "kind": "attachment_image", "filename": "image.png", "source_url": "https://example.test/image",
        "raw_bytes": raw, "mime_type": "image/png",
    }])

    with TestClient(app) as client:
        def document_data(operation, args, status=200):
            response = client.post(f"/api/document-data/{operation}", json=args)
            assert response.status_code == status, response.text
            return response.json()

        detail = document_data("read", {
            "document_ref": f"knu:document:{content_id}", "scope": "attachments",
        })
        attachment, = detail["attachments"]
        pages = document_data("pages", {"file_ref": attachment["file_ref"], "page_start": 1})
        page, = pages["pages"]
        page_pixels = base64.b64decode(pages["images"][0]["data_base64"])
        assert page["image_sha256"] == hashlib.sha256(page_pixels).hexdigest()

        args = {
            "file_ref": attachment["file_ref"], "page_number": 1,
            "page_image_sha256": page["image_sha256"], "bbox": [.1, .2, .8, .9],
        }
        cropped = document_data("crop", args)
        assert cropped["status"] == "ok"
        figure, = cropped["related_images"]
        assert figure["bbox_pixels"] == [20, 20, 160, 90]
        assert figure["reference"] == f"[그림:{figure['asset_id']}]"
        returned = base64.b64decode(cropped["images"][0]["data_base64"])
        with Image.open(io.BytesIO(returned)) as pixels:
            assert pixels.size == (140, 70)
            assert ImageChops.difference(pixels.convert("RGB"), original.crop((20, 20, 160, 90))).getbbox() is None

        repeated = document_data("crop", args)
        assert repeated["related_images"][0]["asset_id"] == figure["asset_id"]
        document_data("crop", {**args, "page_image_sha256": "0" * 64}, status=422)
        saved_crop = client.get(urlsplit(figure["url"]).path)
        assert saved_crop.status_code == 200 and saved_crop.content == returned
        saved_original = client.get(urlsplit(attachment["download_url"]).path)
        assert saved_original.status_code == 200 and saved_original.content == raw

# Share the guarded, dedicated-database-only fixture.
from test_database_assets import database
