"""Extract PDF text/tables and preserve picture pixels without semantic inference."""
from __future__ import annotations

import hashlib
import io
import json
from pathlib import Path
from bs4 import BeautifulSoup
from PIL import Image
from parsers import pdf_engine
from extractors.page_assets import root as page_root

VERSION=6


def _figure(data,region,number,offset,context,root,*,original_text=''):
    with Image.open(io.BytesIO(data)) as image:
        size=list(image.size);crop=image.crop(tuple(region['bboxPixels']))
        output=io.BytesIO();crop.save(output,'PNG');pixels=output.getvalue()
    sha=hashlib.sha256(pixels).hexdigest()
    path=root/f'figure-{number:05d}-{offset:04d}-{sha[:12]}.png';path.write_bytes(pixels)
    figure={'number':offset,'marker':f'[그림 {offset}]','label':f'그림 {offset}',
        'filename':path.name,'storagePath':str(path),'sha256':sha,'pageNumber':number,
        'bboxPixels':region['bboxPixels'],'bboxNormalized':region['bboxNormalized'],
        'bboxCoordinateSize':size,'regionId':region['id'],'matchMethod':'detector_region_id',
        'width':crop.width,'height':crop.height,'context':context,
        'analysis':{'engine':'source_image','status':'complete','requiresReview':False,'ocrText':original_text}}
    stored={'kind':'figure','text':'','image':{'sha256':sha,'number':offset,'filename':path.name,'label':figure['label']},'bbox':region['bboxNormalized'],'bbox_unit':'normalized'}
    asset={'kind':'attachment_document_image','filename':path.name,'storage_path':str(path),
        'sha256':sha,'mime_type':'image/png','width':crop.width,'height':crop.height,
        'figure':figure,'analysis':figure['analysis']}
    return stored,figure,asset


def read_page(pdf, number, filename, digest, assets_root, *, structure, figure_offset=0, use_cache=True):
    import pymupdf
    from office_engine.blocks import build,table_from_html

    info = structure['pages'][number - 1]
    result = {'pageNumber':number,'searchText':'','status':'complete','requiresReview':False,
              'figures':[],'figure_count':0,'derived_assets':[],'figure_contents':[],'errors':[],'regions':[],
              'extractionEngine':pdf_engine.ENGINE,'route':'native','table_structure_status':'not_detected'}
    try:
        from api import document_model
        content = pdf_engine.extract_page(pdf, number - 1, force_ocr=info['requiresVisualOcr'],
            recognizer=document_model.extract, allow_ocr=document_model.enabled())
    except Exception as error:
        # Preserve readable native evidence, but never turn an extraction failure
        # into a full-page VLM request or a silently complete curriculum record.
        text = pdf[number - 1].get_text() if info['textType'] == 'native' else ''
        result.update(searchText=text,blocks=[{'kind':'text','text':text,'page_start':number,'page_end':number,'extraction_method':'native_recovery'}] if text else [],
                      status='failed', requiresReview=True, table_structure_status='unavailable',
                      errors=[f'{type(error).__name__}: {error}'])
        return result
    result['metrics'] = content['metrics']
    result['extractionEngine'] = content.get('engine', pdf_engine.ENGINE)
    result['contentMethod'] = content.get('extraction_method', 'pdf_native')
    result['route'] = 'blank' if content['blank'] else 'ocr' if content['metrics']['ocr_calls'] else 'native'
    if content.get('ocr_skipped'):
        result.update(status='skipped',route='ocr_disabled',table_structure_status='unavailable',skipReason='ocr_disabled')
    result['errors'].extend(content['errors'])
    if content['tables']:
        result['table_structure_status'] = 'extracted'
    parts = []
    page = pdf[number - 1]
    scale = min(2, 2000 / max(page.rect.width, page.rect.height))
    pixels = None
    root = page_root(assets_root, digest)
    for index, block in enumerate(content['blocks']):
        if block['kind'] == 'table':
            cells = block.get('cells') or []
            # PyMuPDF4LLM can return cell rectangles here. Its HTML carries
            # the text and merged-cell structure when no normalized grid exists.
            table = block if cells and isinstance(cells[0], dict) else table_from_html(block['html'])
            parts.append({'kind':'table','table':table,'bbox':block['bbox'],'bbox_unit':'pdf_points'})
        elif block['kind'] == 'text':
            parts.append({'kind':'text','text':block['text'],'bbox':block['bbox'],'bbox_unit':'pdf_points',
                          **{key: block[key] for key in ('text_role', 'list_item_ends') if key in block}})
        elif block.get('excluded'):
            result.setdefault('skippedRegions', []).append({'bbox':block['bbox'],'reason':block['excluded']})
        else:
            if pixels is None:
                pixmap = page.get_pixmap(matrix=pymupdf.Matrix(scale, scale), alpha=False)
                pixels = pixmap.tobytes('png')
                pixel_size = (pixmap.width, pixmap.height)
            box = block['bbox']
            bounds = [max(0, box[0]/content['width']),max(0, box[1]/content['height']),
                      min(1, box[2]/content['width']),min(1, box[3]/content['height'])]
            region = {'id':f'r{len(result["regions"])+1}', 'bboxNormalized':bounds,
                      'bboxPixels':[bounds[0]*pixel_size[0],bounds[1]*pixel_size[1],
                                    bounds[2]*pixel_size[0],bounds[3]*pixel_size[1]]}
            result['regions'].append(region)
            context = '\n'.join(b.get('text','') for b in content['blocks'][max(0,index-2):index+3]
                                if b['kind'] == 'text')[:3000]
            try:
                markup, figure, asset = _figure(pixels, region, number,
                    figure_offset + len(result['figures']) + 1, context, root,
                    original_text=block.get('text',''))
                if markup:
                    parts.append(markup)
                if figure:
                    result['figures'].append(figure)
                    result['derived_assets'].append(asset)

            except Exception as error:
                result['errors'].append(f'그림 {region["id"]}: {type(error).__name__}: {error}')
    result['blocks']=[{**b,'page_start':number,'page_end':number,'extraction_method':result['contentMethod']} for b in parts]
    result['searchText']=build(result['blocks'],filename=filename,source_digest=digest)['text']
    result['figure_count'] = len(result['figures'])
    if result['figures']:
        result['route'] += '_with_figures'
    if result['errors']:
        result.update(status='needs_review', requiresReview=True)
    return result


def assemble(pages,filename,digest):
    from extractors.source_document import build_document
    figures=[f for p in pages for f in p['figures']]
    document=build_document(filename=filename,source_digest=digest,format_name='pdf',page_count=len(pages),blocks=[b for p in pages for b in p.get('blocks',[])])
    text=document['text']
    engines={p['extractionEngine'] for p in pages};engine=next(iter(engines)) if len(engines)==1 else pdf_engine.ENGINE
    document.update(content_format='blocks',extraction_engine=engine,pagination_status='available',
        table_structure_status='unavailable' if any(p['table_structure_status']=='unavailable' for p in pages) else 'extracted' if any(b['kind']=='table' for b in document['blocks']) else 'not_detected',
        page_status=[{'page':p['pageNumber'],'status':p['status'],'route':p['route'],'extraction_engine':p['extractionEngine'],'errors':p['errors'],'metrics':p.get('metrics',{})} for p in pages])
    by_page={p['pageNumber']:p for p in pages}
    for block in document['blocks']:
        p=by_page.get(block.get('page_start'),pages[0]);block['extraction_method']=p.get('contentMethod',p['extractionEngine'])
    return {'text':text,'document':document,'pages':pages,'figures':figures,
        'derived_assets':[a for p in pages for a in p['derived_assets']],
        'figure_contents':[a for p in pages for a in p['figure_contents']],
        'requiresReview':any(p['requiresReview'] for p in pages),'safe_partial':True,
        'warnings':[error for p in pages for error in p['errors']],'engine':engine}


def analyze_pdf(data, filename, *, assets_root,
                progress_callback=None, use_cache=True, structure=None, page_range=None):
    import pymupdf
    from parsers.pdf_structure import analyze_pdf_structure
    structure = structure or analyze_pdf_structure(data)
    digest = hashlib.sha256(data).hexdigest()
    pages = []
    with pymupdf.open(stream=data, filetype='pdf') as pdf:
        first, last = page_range or (1, len(pdf))
        if not 1 <= first <= last <= len(pdf):
            raise ValueError('PDF 페이지 범위가 올바르지 않습니다.')
        for number in range(first, last + 1):
            if progress_callback:
                progress_callback({'page':number,'page_count':len(pdf),'status':'processing'})
            result = read_page(pdf, number, filename, digest, assets_root, structure=structure,
                figure_offset=sum(len(p['figures']) for p in pages), use_cache=use_cache)
            pages.append(result)
            if progress_callback:
                progress_callback({'page':number,'page_count':len(pdf),'status':result['status'],'route':result['route']})
    result = assemble(pages, filename, digest)
    if page_range is not None:
        result['document']['page_count'] = structure['pageCount']
    return result
