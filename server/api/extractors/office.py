"""Office ingestion through the shared LibreOffice document engine."""
from __future__ import annotations
from copy import deepcopy
from pathlib import Path

from office_engine import extract as extract_office

OFFICE_EXTENSIONS={'.doc','.docx','.ppt','.pptx','.xls','.xlsx'}


def read_office(data:bytes,filename:str,assets_root:Path)->dict:
    extension=Path(filename).suffix.lower()
    if extension not in OFFICE_EXTENSIONS:raise ValueError('지원하지 않는 Office 형식입니다.')
    result=extract_office(data,filename,assets_root)
    import hashlib,json
    from office_engine.blocks import build
    blocks=deepcopy(result['blocks']);figures=[];assets=[]
    for block in blocks:
        for raw in block.pop('images',[]):
            source=Path(raw['path']);pixels=source.read_bytes();digest=hashlib.sha256(pixels).hexdigest()
            figure={**{k:raw[k] for k in ('matchMethod','composedObjects','bboxPdfPoints') if k in raw},'number':raw['number'],'sha256':digest,'filename':source.name,'storagePath':str(source),
                'pageNumber':None,'slideNumber':raw.get('slide_number'),'source_location':raw.get('source_location'),
                'label':f"그림 {raw['number']}",'analysis':{'status':'complete','engine':'source_image'}}
            from PIL import Image
            with Image.open(source) as opened:mime=Image.MIME.get(opened.format,'application/octet-stream')
            figures.append(figure);assets.append({'kind':'attachment_document_image','filename':source.name,'storage_path':str(source),
                'sha256':digest,'mime_type':mime,'figure':figure,'analysis':figure['analysis']})
            block['image']={**block.get('image',{}),'sha256':digest,'number':raw['number'],'filename':source.name}
    document=build(blocks,filename=filename,source_digest=result['source_sha256'],format_name=extension[1:])
    from office_engine.embedded_ocr import enrich
    from api import document_model
    if document_model.enabled():
        document,image_ocr=enrich(document,assets,assets_root,document_model.extract)
    else:
        document['ocr_status']='disabled'
    structured={'text':document['text'],'document':document,'figures':figures,'derived_assets':assets,'figure_contents':[],
                'review_reasons':[],'review_required':False}
    warnings=list(result['warnings'])
    for figure in structured.get('figures',[]):
        analysis=figure.get('analysis') or {}
        if analysis.get('requiresReview') or analysis.get('status') in {'failed','blocked'}:
            warnings.append(f"Office image {figure['number']}: "+str(analysis.get('error') or '; '.join(analysis.get('errors') or []) or 'analysis requires review'))
    structured.update(engine=result['engine'],warnings=warnings,review_required=bool(warnings),
        chart_contexts=result['chart_contexts'],unlocated_chart_contexts=result['unlocated_chart_contexts'],structure_path=str(Path(result['folder'])/'native.json'))
    structured['document']['content_format']='blocks'
    if extension in {'.ppt','.pptx'}:
        structured['document'].pop('page_count',None)
        structured['document']['slide_count']=len(result['native']['slides'])
    from extractors.office_render import attach_view,rendered_metadata
    rendered=rendered_metadata(result)
    attach_view(structured,rendered,filename)
    if extension in {'.doc','.docx','.xls','.xlsx'}:
        structured['document'].update(page_count=rendered['unit_count'],pagination_status='available')
    return structured
