"""Storage-independent document operations. Providers own authorization and persistence."""
from __future__ import annotations
from typing import Protocol
import hashlib,io,json
from PIL import Image
from common_tools.references import parse, annotate, reference
from common_tools.read_references import read_arguments


class DocumentProvider(Protocol):
    def document(self, key: str) -> dict | None: ...
    def file(self, key: str) -> dict: ...
    def file_document_key(self, key: str) -> str | int | None: ...
    def image(self, key: str) -> tuple[bytes,str,str]: ...
    def image_reference(self, key: str, label: str) -> dict: ...
    def save_crop(self, source: dict, page: int, pixels: bytes, metadata: dict) -> dict: ...


class DocumentService:
    def __init__(self, providers: dict[str,DocumentProvider]):
        self.providers=dict(providers)

    def resolve(self, ref, kind):
        name,key=parse(ref,kind)
        if name not in self.providers:
            raise ValueError('등록되지 않은 자료 공급자입니다.')
        return name,self.providers[name],key

    async def read(self, document_ref=None, *, file_ref=None, scope=None, source_ref=None, **args):
        import anyio
        from common_tools.document_read import read_document
        if source_ref is not None:
            if any(value is not None for value in (document_ref, file_ref, scope, args.get('page_start'),args.get('page_end'))):
                raise ValueError('원문 참조는 다른 문서·파일·페이지 범위와 함께 지정할 수 없습니다.')
            location = read_arguments(source_ref)
            document_ref = location.pop('document_ref')
            file_ref = location.pop('file_ref', None)
            scope = location.pop('scope', None)
            if 'start_row' in location:
                first, last = location['start_row'], location['end_row']
                start = args.get('start_row') if args.get('start_row') is not None else first
                end = args.get('end_row') if args.get('end_row') is not None else last
                if not first <= start <= end <= last:
                    raise ValueError('원문 참조의 표 행 범위를 벗어났습니다.')
                location.update(start_row=start,end_row=end)
            args.update(location)
        if document_ref is None and file_ref is not None and (args.get('page_start') is not None or scope == 'attachment'):
            name,provider,key=self.resolve(file_ref,'file')
            owner=await anyio.to_thread.run_sync(provider.file_document_key,key)
            if owner is None:
                return {'status':'not_found','file_ref':file_ref,'content':None}
            document_ref=reference(name,'document',owner)
        if document_ref is None:
            raise ValueError('source_ref, document_ref 또는 읽을 범위를 지정한 file_ref가 필요합니다.')
        if ((scope == 'document' and file_ref is not None)
                or (scope == 'attachment' and file_ref is None)):
            raise ValueError('요청한 읽기 범위와 파일 참조가 일치하지 않습니다.')
        name,provider,key=self.resolve(document_ref,'document')
        document=await anyio.to_thread.run_sync(provider.document,key)
        if document is None:
            return {'status':'not_found','document_ref':document_ref,'content':None}
        has_page_range = args.get('page_start') is not None or args.get('page_end') is not None
        if ((scope == 'body' and (file_ref is not None or has_page_range))
                or (scope == 'attachments' and file_ref is None and has_page_range)):
            return {'status':'invalid_scope','reason':'scope_cannot_be_combined_with_attachment_pages',
                    'document_ref':document_ref,'content':None,'has_more':False}
        if scope == 'attachments' and file_ref is None:
            return annotate({'status':'ok','document_ref':document_ref,'title':document['title'],
                             'url':document['url'],'attachments':document['attachments']},name)
        attachment_id=None
        if file_ref is not None:
            file_name,_,file_key=self.resolve(file_ref,'file')
            if file_name!=name:
                raise ValueError('문서와 파일의 자료 공급자가 다릅니다.')
            # Match the actual owner document; do not independently load a foreign file.
            owned=next((a for a in document.get('attachments',[]) if str(a['attachment_id'])==file_key),None)
            if owned is None:
                return {'status':'invalid_scope','reason':'attachment_not_in_document','content':None,'has_more':False,'related_images':[]}
            attachment_id=owned['attachment_id']
        result=await read_document(document,attachment_id=attachment_id,body_only=scope=='body',**args)
        if result.get('status') in {'unavailable','invalid_scope'} and result.get('reason') in {
                'stored_blocks_unavailable','no_stored_blocks_in_requested_pages','attachment_id_required'}:
            actions=[]
            if source_ref is None and any(block.get('attachment_id') is None for block in document.get('blocks',[])):
                actions.append({'tool':'documents_read','arguments':{'document_ref':document_ref,'start_block':1},
                    'scope':'document','description':'Stored document-scope text and tables are available. This is a separate scope from the requested attachment pages.'})
            if file_ref and args.get('page_start') and owned.get('page_image_supported'):
                actions.append({'tool':'documents_get_pages','arguments':{'file_ref':file_ref,
                    'page_start':args['page_start'],'page_end':args.get('page_end') or args['page_start']},
                    'scope':'page_image','description':'View the requested original page pixels.'})
            if actions:result['next_actions']=actions
        if result.get('next_arguments'):
            nxt=result['next_arguments'];nxt.pop('content_id',None);nxt.pop('attachment_id',None)
            if source_ref is not None:
                nxt.pop('page_start', None)
                nxt.pop('page_end', None)
                nxt['source_ref']=source_ref
            else:
                nxt['document_ref']=document_ref
                if file_ref is not None:nxt['file_ref']=file_ref
                if scope is not None:nxt['scope']=scope
        result=annotate(result,name)
        result['document_ref']=document_ref
        if source_ref is not None:
            result['source_ref']=source_ref
        from common_tools.execution_state import execution_state
        span=result.get('returned_range') or {};row='row_start' in span
        position={'start':span.get('row_start' if row else 'start_block'),
                  'end':span.get('row_end' if row else 'end_block')}
        location={**result.get('selected_scope',{}),'unit':'row' if row else 'block'}
        if row:location['block']=span['start_block']
        scope=hashlib.sha256(json.dumps([document_ref,result.get('source_hash'),location],sort_keys=True,ensure_ascii=False).encode()).hexdigest()
        sources=([{'ref':document_ref,'revision':result.get('source_hash'),'range':position,'location':location}]
            if all(type(v) is int for v in position.values()) else [])
        continuations=([{'arguments':result['next_arguments']}] if result.get('next_arguments') else [])
        continuations.extend(result.get('next_actions',[]))
        result['execution_state']=execution_state(scope=scope,unit=location['unit'],
            continuations=continuations,sources=sources)
        return result

    def pages(self,file_ref,page_start,page_end=None):
        from extractors.attachment_pages import read_pages,validate_page_range,pagination_metadata
        name,provider,key=self.resolve(file_ref,'file');source=provider.file(key)
        metadata=pagination_metadata(source['filename'],source['document'])
        validate_page_range(source['filename'],source['document'],page_start,page_end)
        pages,total=read_pages(source['data'],source['filename'],page_start,page_end,document=source['document'],view_data=source.get('view_data'))
        for page in pages:
            if page.get('image'):
                with Image.open(io.BytesIO(page['image'])) as image:
                    page.update(image_width=image.width,image_height=image.height,image_sha256=hashlib.sha256(page['image']).hexdigest(),coordinate_space='normalized_0_1')
        result={k:v for k,v in source.items() if k not in {'data','view_data','document'}}
        slides=bool(pages and pages[0]['page_basis']=='slide')
        result.update(metadata,status='ok',file_ref=file_ref,**{'slide_count' if slides else 'page_count':total,'slides' if slides else 'pages':[{k:v for k,v in page.items() if k!='image'} for page in pages]})
        return annotate(result,name),[p['image'] for p in pages if p.get('image')]

    def image(self,image_ref):
        name,provider,key=self.resolve(image_ref,'image');raw,mime,label=provider.image(key)
        with Image.open(io.BytesIO(raw)) as source:
            image=source.convert('RGB');image.thumbnail((2048,2048));out=io.BytesIO();image.save(out,'PNG')
        # Publication and browser references belong to the provider, not this engine.
        info=provider.image_reference(key,label)
        return annotate({'status':'ok','image_ref':image_ref,'image_sha256':hashlib.sha256(out.getvalue()).hexdigest(),'related_images':[info]},name),[out.getvalue()]

    def crop(self,file_ref,page_number,page_image_sha256,bbox):
        from extractors.attachment_pages import read_pages,validate_page_range
        from extractors.page_crop import crop
        name,provider,key=self.resolve(file_ref,'file');source=provider.file(key)
        validate_page_range(source['filename'],source['document'],page_number)
        pages,_=read_pages(source['data'],source['filename'],page_number,document=source['document'],view_data=source.get('view_data'))
        if not pages[0].get('image'):raise ValueError('이 페이지의 원본 화면을 제공할 수 없습니다.')
        pixels,metadata=crop(pages[0]['image'],bbox,page_image_sha256)
        asset=provider.save_crop(source,page_number,pixels,metadata)
        return annotate({'status':'ok','file_ref':file_ref,'page_number':page_number,'related_images':[asset]},name),[pixels]

    def spreadsheet(self,file_ref,args):
        import json
        from extractors.excel_cells import read_workbook
        from common_tools.spreadsheets import query_workbook
        name,provider,key=self.resolve(file_ref,'file');source=provider.file(key)
        result=query_workbook(read_workbook(source['data'],source['filename']),args)
        result.update(retrieval_method='original_excel_cells',source={k:v for k,v in source.items() if k in {'filename','sha256','download_url','notice_title'}},file_ref=file_ref)
        size=len(json.dumps(result,ensure_ascii=False))
        if size>24000:
            return {'status':'result_exceeds_budget','required_chars':size,'file_ref':file_ref,'retrieval_method':'original_excel_cells','message':'원문 행을 자르지 않았습니다. sheet를 지정하거나 limit을 줄여 재조회하세요.'}
        return annotate(result,name)
