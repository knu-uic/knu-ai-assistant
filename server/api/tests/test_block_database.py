"""Dedicated PostgreSQL: block edits, immutable originals, tables and picture references."""
import copy,hashlib,io
from pathlib import Path
import pytest,pymupdf,psycopg
from PIL import Image
from test_database_assets import database
from test_block_documents import sample
from api.editorial import DocumentEdit
from db import documents,editorial


def test_edit_publish_reindexes_blocks_and_preserves_pdf_and_photo(database,monkeypatch):
 from embedding import embed
 from api.runtime_settings import load_settings
 from common_tools.document_read import read_document
 import asyncio
 dsn,_,cid,_=database;doc=sample()
 with pymupdf.open() as pdf:pdf.new_page();raw=pdf.tobytes()
 image=io.BytesIO();Image.new('RGB',(200,100),'blue').save(image,'PNG');pixels=image.getvalue();digest=hashlib.sha256(pixels).hexdigest();doc['blocks'][2]['image']['sha256']=digest
 documents.insert_assets(cid,[
  {'kind':'attachment_pdf','filename':'source.pdf','source_url':'https://example.test/source.pdf','mime_type':'application/pdf','raw_bytes':raw,'extracted_text':doc['text'],'extra':{'document':doc}},
  {'kind':'attachment_document_image','filename':'photo.png','source_url':'https://example.test/source.pdf','mime_type':'image/png','raw_bytes':pixels,'extra':{'parentAttachment':'source.pdf','figure':{'number':1,'sha256':digest},'analysis':{'status':'complete'}}}])
 before=editorial.get_editorial(cid);value=copy.deepcopy(before['draft']);assert value['assets'][0]['document']['version']==3
 editor=value['assets'][0]['editor'];editor['content'][1]['content'][0]['content'][1]['content'][0]['content'][0]['text']='08:15'
 edit=DocumentEdit(version=before['version'],source_token=before['source_token'],title=value['title'],summary=value['summary'],body_editor=value['body_editor'],assets=[{'id':a['id'],'editor':a['editor']} for a in value['assets']],notice_metadata=value['notice_metadata'])
 saved=editorial.save_draft(cid,edit);assert saved['version']==1 and '08:15' in saved['draft']['assets'][0]['document']['text']
 dimension=load_settings()['embedding']['dimension'];vector=[1.]+[0.]*(dimension-1)
 def embed_new(title,body,attachments):
  prepared=embed.prepare_document_chunks(title,body,attachments,include_provenance=True)
  assert any('08:15' in row[1] for row in prepared)
  assert all('<ocr>' not in row[1] and '<page ' not in row[1] for row in prepared)
  from embedding.search_inputs import embed_prepared
  class Embedder:
   def embed_documents(self, texts):
    assert all('<table>' not in t and '<ocr>' not in t for t in texts)
    return [vector for _ in texts]
  return embed_prepared(prepared,Embedder(),dimension=dimension)
 monkeypatch.setattr(embed,'embed_document_chunks',embed_new)
 editorial.publish(cid,1)
 with psycopg.connect(dsn) as conn:
  assert conn.execute("SELECT data FROM content_asset_blob b JOIN content_asset a USING(asset_id) WHERE content_id=%s AND kind='attachment_pdf'",(cid,)).fetchone()[0]==raw
  assert conn.execute("SELECT data FROM content_asset_blob b JOIN content_asset a USING(asset_id) WHERE content_id=%s AND kind='attachment_document_image'",(cid,)).fetchone()[0]==pixels
  assert any('08:15' in row[0] for row in conn.execute('SELECT content FROM content_chunk WHERE content_id=%s',(cid,)))
 selected=documents.get_stored_document(cid,content_type='notice');answer=asyncio.run(read_document(selected))
 assert '08:15' in answer['content'] and '<table>' in answer['content']
 assert len(answer['related_images'])==1 and answer['related_images'][0]['sha256']==digest
 assert '[그림:' in answer['content']
 after=editorial.get_editorial(cid);assert '08:11' in after['original']['assets'][0]['document']['text']
 with pytest.raises(Exception):editorial.save_draft(cid,edit)
