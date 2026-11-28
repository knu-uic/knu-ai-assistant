"""Block storage must preserve source semantics through extraction, editing and search."""
import asyncio,hashlib,io,json
from pathlib import Path
import pytest,pymupdf
from PIL import Image
from office_engine.blocks import build,normalize,table_from_html,render
from office_engine.editor_blocks import to_editor,from_editor
from extractors.source_document import source_units


def sample():
 return build([{'kind':'text','text':'Literal <img> & source','page_start':1,'page_end':1},
  {'kind':'table','page_start':1,'page_end':1,'table':{'rows':2,'cells':[
   {'row':0,'column':0,'rowspan':2,'colspan':1,'text':'3단지'},
   {'row':0,'column':1,'text':'08:11'},{'row':1,'column':1,'text':'09:11'}]}},
  {'kind':'figure','page_start':1,'page_end':1,'image':{'number':1,'sha256':'a'*64,'asset_id':27}}],filename='source.pdf',source_digest='b'*64,page_count=1,page_basis='original')


def test_plain_text_is_not_markup_and_merges_are_native_fields():
 doc=sample();assert doc['version']==3 and doc['content_format']=='blocks'
 assert '<img>' in doc['text'] and '<ocr>' not in doc['text']
 assert doc['blocks'][1]['table']['cells'][0]['rowspan']==2
 for b in doc['blocks']:assert doc['text'][b['start']:b['end']]==b['text']
 text,source=next(source_units(doc));assert '<img>' in text and source['spans'][1]['kind']=='table'
 assert source['image_refs'][0]['asset_id']==27
 assert '&lt;img&gt;' in render(doc) and '<page' not in render(doc)


def test_editor_changes_cell_and_preserves_original_page_image_and_merge():
 doc=sample();editor=to_editor(doc)
 editor['content'][1]['content'][0]['content'][1]['content'][0]['content'][0]['text']='08:15'
 changed=from_editor(editor,doc)
 assert '08:15' in changed['text'] and '08:11' not in changed['text']
 assert changed['blocks'][1]['table']['cells'][0]['rowspan']==2
 assert changed['blocks'][1]['page_start']==1
 assert changed['blocks'][2]['image']==doc['blocks'][2]['image']
 editor['content'][2]['attrs']['image']['sha256']='c'*64
 with pytest.raises(ValueError):from_editor(editor,doc)


def test_old_storage_is_rejected_instead_of_migrated():
 with pytest.raises(ValueError):normalize({'version':2,'text':'<page number="1"><ocr>원문</ocr></page>'})


def test_pdf_adapter_keeps_source_engine_blocks_without_custom_html(tmp_path):
 from extractors.pdf_document import analyze_pdf
 with pymupdf.open() as pdf:
  page=pdf.new_page();page.insert_text((20,40),'Block storage test PDF');raw=pdf.tobytes()
 result=analyze_pdf(raw,'source.pdf',assets_root=tmp_path)
 assert result['document']['content_format']=='blocks' and 'Block storage test PDF' in result['text']
 assert not any(tag in result['text'] for tag in ['<ocr>','<page','<figure'])
 assert all(b['page_start']==1 for b in result['document']['blocks'])


@pytest.mark.parametrize('suffix',['doc','docx','xls','xlsx','ppt','pptx'])
def test_real_office_files_have_editable_canonical_tables(suffix,tmp_path,monkeypatch):
 from api import document_model
 from extractors.office import read_office
 monkeypatch.setattr(document_model, 'enabled', lambda: False)
 path=Path(__file__).parent/'fixtures/office/controls'/('fixture.'+suffix)
 result=read_office(path.read_bytes(),path.name,tmp_path)
 doc=result['document'];assert doc['content_format']=='blocks' and '51038' in doc['text']
 assert any(b['kind']=='table' and b['table']['cells'] for b in doc['blocks'])
 assert any(b['kind']=='figure' and b['image']['sha256'] for b in doc['blocks'])
 assert from_editor(to_editor(doc),doc)['text']==doc['text']
 assert not any(tag in doc['text'] for tag in ['<ocr>','<slide','<page','<figure'])


def test_document_detail_emits_real_references_from_block_fields():
 from common_tools.document_read import read_document
 doc=sample();r=asyncio.run(read_document({'content_id':1,'content':doc['text'],'blocks':doc['blocks']}))
 assert '<table>' in r['content'] and '[그림:27]' in r['content']
 assert r['related_images'][0]['asset_id']==27
 assert r['block_locations'][1]['page_start']==1


def test_nested_table_caption_and_photo_survive_editor_roundtrip():
 from office_engine.blocks import answer_text
 nested={'kind':'table','table':{'caption':'시간표','rows':1,'cells':[{'row':0,'column':0,'text':'08:11'}]}}
 doc=build([{'kind':'table','table':{'caption':'안내','rows':1,'cells':[{'row':0,'column':0,'text':'08:11','blocks':[nested,{'kind':'figure','image':{'sha256':'a'*64,'asset_id':27}}]}]}}])
 changed=from_editor(to_editor(doc),doc)
 assert changed['text']==doc['text']
 assert changed['blocks'][0]['table']['caption']=='안내'
 assert '[그림:27]' in answer_text(changed['blocks'][0])
 assert '<table>' in changed['blocks'][0]['table']['cells'][0]['blocks'][0]['table']['html']


def test_search_projects_literal_code_and_merged_rows_without_markup():
 from embedding.embed import prepare_document_chunks
 from embedding.search_inputs import embed_prepared
 inputs=[]
 class Embedder:
  def embed_documents(self,texts):inputs.extend(texts);return [[1.,0.] for _ in texts]
 doc=sample();prepared=prepare_document_chunks('제목','',[{'name':'source.pdf','text':doc['text'],'document':doc}],include_provenance=True)
 result=embed_prepared(prepared,Embedder(),dimension=2)
 assert any('Literal <img>' in text for text in inputs)
 assert any('3단지; 08:11' in text for text in inputs) and any('3단지; 09:11' in text for text in inputs)
 assert not any('<table>' in text or '<ocr>' in text for text in inputs)
 assert all('content' in segment and 'source' in segment for row in result for segment in row[5]['_search_segments'])


def test_embedded_image_ocr_is_searchable_without_semantic_caption(tmp_path):
 from office_engine.embedded_ocr import enrich
 image=io.BytesIO();Image.new('RGB',(200,100),'white').save(image,'PNG');data=image.getvalue();digest=hashlib.sha256(data).hexdigest();path=tmp_path/'code.png';path.write_bytes(data)
 doc=build([{'kind':'figure','slide_number':1,'image':{'sha256':digest,'number':1}}],filename='code.pptx')
 calls=[]
 def recognize(image):calls.append(1);return {'blocks':[{'type':'text','content':'Toast.makeText();','bbox':[0,0,1,1]}]}
 changed,_=enrich(doc,[{'sha256':digest,'storage_path':str(path)}],tmp_path,recognize)
 assert 'Toast.makeText();' in changed['text'] and changed['blocks'][1]['slide_number']==1
 edited=from_editor(to_editor(changed),changed);assert edited['blocks'][1]['parent_image_sha256']==digest
 enrich(doc,[{'sha256':digest,'storage_path':str(path)}],tmp_path,recognize);assert len(calls)==1
 assert not any(b.get('origin')=='generated' for b in changed['blocks'])
