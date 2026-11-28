"""Synthetic data behind real KNU contracts; never replace the tool catalog.

Only storage/search access is stubbed. A call outside the fixture's data scope
fails the test before reaching a live portal, LMS or database.
"""
from copy import deepcopy


def install_document_fixture(monkeypatch, documents):
    from interfaces.http.client import chat
    from interfaces.mcp import server
    from api import document_review_workflow as workflow
    docs=deepcopy(documents)
    from extractors.source_document import build_document
    for document in docs.values():
        document['blocks']=build_document(document['content'])['blocks']
        document.update(source_kind='notice',url=f"https://example.test/{document['content_id']}",
                        attachments=[],figures=[])
    events=[]
    async def scope(_):
        return {'department':None,'profile_department':None,'profile_grade':None,
                'profile_admission_year':None,'automatic_department':True}
    def search(*args,**kwargs):
        return {'status':'ok','candidates':[{'content_id':d['content_id'],'title':d['title'],
            'url':d['url']} for d in docs.values()],'evidence_chunks':[]}
    def read(content_id=None,url=None,content_type='all'):
        return docs.get(content_id) if content_id else next((d for d in docs.values() if d['url']==url),None)
    monkeypatch.setattr(server,'_personalization',scope)
    monkeypatch.setattr(server,'search_documents',search)
    monkeypatch.setattr('adapters.knu_documents.get_stored_document',read)
    monkeypatch.setattr(workflow,'get_stored_document',read)
    dispatch=chat._run_tool_call
    async def recorded(allowed,name,arguments,student_id,**kwargs):
        if name not in {'knu_documents_search','knu_documents_lookup',
                        'documents_read'}:
            raise AssertionError('Fixture does not support this data access: '+name)
        if name=='knu_documents_lookup':raise AssertionError('Fixture has no SQL listing data')
        result=await dispatch(allowed,name,arguments,student_id,**kwargs)
        events.append({'name':name,'arguments':deepcopy(arguments),'result':deepcopy(result.structured_content)})
        return result
    monkeypatch.setattr(chat,'_run_tool_call',recorded)
    return docs,events
