"""Common operations work without a school backend; source and owner boundaries hold."""
import asyncio,hashlib
from copy import deepcopy
from uuid import uuid4
import pytest
import pymupdf
from office_engine.blocks import build
from common_tools.documents import DocumentService
from common_tools.conversations import ConversationService,Search,Read
from common_tools.references import annotate


class FileProvider:
    """Test host serving an actual uploaded file from an owner-specific directory."""
    def __init__(self,root):
        self.root=root;self.calls=[]
        doc=pymupdf.open();doc.new_page().insert_text((72,72),'Uploaded document');doc.save(root/'source.pdf');doc.close()
        stored=build([{'kind':'text','text':'Uploaded document','attachment_id':'source.pdf','page_start':1,'page_end':1}])
        self.stored={'content_id':'upload','blocks':stored['blocks'],'attachments':[{'attachment_id':'source.pdf','filename':'source.pdf','page_count':1}]}
    def document(self,key):
        self.calls.append(('document',key))
        return deepcopy(self.stored) if key=='upload' else None
    def file_document_key(self, key):
        if key != 'source.pdf':
            raise ValueError('not owned')
        return 'upload'
    def file(self,key):
        self.calls.append(('file',key))
        if key!='source.pdf':raise ValueError('not owned')
        data=(self.root/key).read_bytes()
        return {'attachment_id':key,'filename':key,'data':data,'sha256':hashlib.sha256(data).hexdigest(),'document':{'content_format':'blocks','version':3,'blocks':self.stored['blocks'],'page_count':1},'view_data':None}
    def save_crop(self,source,page,pixels,metadata):
        (self.root/'crop.png').write_bytes(pixels)
        return {'asset_id':'crop.png','reference':'[image:crop.png]',**metadata}
    def image(self,key):return (self.root/key).read_bytes(),'image/png',key
    def image_reference(self,key,label):return {'asset_id':key,'reference':'[image:'+key+']','label':label}


def test_same_common_service_reads_upload_views_and_crops_without_knu(tmp_path):
    provider=FileProvider(tmp_path);service=DocumentService({'uploads':provider})
    result=asyncio.run(service.read('uploads:document:upload',file_ref='uploads:file:source.pdf',page_start=1))
    assert result['status']=='complete' and 'Uploaded document' in result['content']
    assert result['document_ref']=='uploads:document:upload'
    page,images=service.pages('uploads:file:source.pdf',1)
    digest=page['pages'][0]['image_sha256'];assert images[0].startswith(b'\x89PNG')
    crop,images=service.crop('uploads:file:source.pdf',1,digest,[0,0,.5,.5])
    assert crop['related_images'][0]['image_ref']=='uploads:image:crop.png'
    assert (tmp_path/'crop.png').read_bytes()==images[0]
    viewed,pixels=service.image('uploads:image:crop.png');assert viewed['image_ref']=='uploads:image:crop.png' and pixels
    with pytest.raises(ValueError):service.crop('uploads:file:source.pdf',1,'0'*64,[0,0,.5,.5])


def test_reference_namespace_and_document_ownership_are_checked_before_file_access(tmp_path):
    provider=FileProvider(tmp_path);service=DocumentService({'uploads':provider,'other':provider})
    with pytest.raises(ValueError):asyncio.run(service.read('uploads:document:upload',file_ref='other:file:source.pdf'))
    with pytest.raises(ValueError):service.pages('unknown:file:source.pdf',1)
    with pytest.raises(ValueError):service.pages('uploads:document:upload',1)
    result=asyncio.run(service.read('uploads:document:upload',file_ref='uploads:file:someone-else.pdf'))
    assert result['status']=='invalid_scope' and result['content'] is None
    assert not any(kind=='file' for kind,key in provider.calls)


def test_common_read_continuation_contains_public_refs_only(tmp_path):
    provider=FileProvider(tmp_path)
    stored=build([{'kind':'text','text':'A'*600,'attachment_id':'source.pdf','page_start':1,'page_end':1},{'kind':'text','text':'B'*600,'attachment_id':'source.pdf','page_start':1,'page_end':1}])
    provider.stored['blocks']=stored['blocks'];service=DocumentService({'uploads':provider})
    first=asyncio.run(service.read('uploads:document:upload',file_ref='uploads:file:source.pdf',page_start=1,max_chars=1000))
    args=first['next_arguments'];assert args['file_ref']=='uploads:file:source.pdf' and args['document_ref']=='uploads:document:upload'
    assert 'content_id' not in args and 'attachment_id' not in args
    second=asyncio.run(service.read(**args,max_chars=1000))
    assert second['has_more'] is False and 'B'*600 in second['content']


def test_common_conversation_backend_preserves_owner_and_service_scope():
    key=uuid4();calls=[]
    class Backend:
        async def search(self,owner,query,limit):calls.append(owner);return [{'id':key}]
        async def read(self,owner,cid):
            calls.append(owner)
            return {'id':key,'messages':[{'role':'user','content':'private'}]} if owner=='alice' else None
    owner=['alice'];service=ConversationService(Backend(),lambda:owner[0])
    assert asyncio.run(service.search(Search(query='topic')))['reference_only']
    assert asyncio.run(service.read(Read(conversation_id=key)))['content']=='private'
    owner[0]='bob';assert 'error' in asyncio.run(service.read(Read(conversation_id=key)))
    owner[0]=None;assert 'error' in asyncio.run(service.search(Search(query='topic')))
    assert calls==['alice','alice','bob']


def test_catalog_separates_school_and_common_and_removes_old_names():
    from api.document_tools import DOCUMENT_TOOLS
    from interfaces.mcp.server import mcp
    from interfaces.http.client.chat import _tool_catalog
    async def run():
        registered=await mcp.get_tools();client,allowed=await _tool_catalog();return registered,client,allowed
    registered,client,allowed=asyncio.run(run())
    for name in ['documents_read','documents_get_pages','spreadsheets_query','images_read','images_crop_page']:
        assert name not in registered
        assert allowed[name] is DOCUMENT_TOOLS[name]
        assert not any(k in allowed[name].parameters['properties'] for k in ['content_id','attachment_id','asset_id'])
    assert not any(name.startswith(('knu_get_document','knu_get_attachment','knu_get_excel','knu_crop','knu_history')) for name in registered)
    names={t['name'] for t in client};assert {'conversations_search','conversations_read'}<=names
    assert 'knu_submit_online_counseling' not in names
