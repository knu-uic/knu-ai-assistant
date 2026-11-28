import asyncio
from common_tools.documents import DocumentService
from office_engine.blocks import build

def test_unavailable_file_text_offers_explicit_document_scope_without_substituting_content():
 class Provider:
  def document(self,key):
   doc=build([{'kind':'text','text':'Stored original table text.'}])
   return {'content_id':1,'title':'source','blocks':doc['blocks'],'attachments':[{'attachment_id':2,'filename':'source.pdf','page_count':1,'page_image_supported':True}]}
 service=DocumentService({'test':Provider()})
 async def run():
  unavailable=await service.read('test:document:1',file_ref='test:file:2',page_start=1)
  assert unavailable['status']=='unavailable' and unavailable['content'] is None
  actions=unavailable['next_actions'];assert actions[0]['arguments']=={'document_ref':'test:document:1','start_block':1}
  assert actions[1]['tool']=='documents_get_pages' and actions[1]['arguments']['file_ref']=='test:file:2'
  original=await service.read(**actions[0]['arguments'])
  assert original['status']=='complete' and 'Stored original table text.' in original['content']
  assert original['selected_scope']['kind']=='document'
 asyncio.run(run())
