"""Source-only raster recognition. No semantic captions or VLM calls."""
from pathlib import Path
import hashlib,io,math
from PIL import Image,ImageOps

VERSION=2


def preserve(data, mime='image/png', filename='', context=''):
    return {'status':'complete','engine':'source_image','requiresReview':False,
            'ocrText':'','searchText':'','sourceDigest':hashlib.sha256(data).hexdigest()}


def read(data, filename, root, recognize, parse_table):
    from parsers.mineru_layout import list_blocks, text_structure

    with Image.open(io.BytesIO(data)) as source:
        if source.width*source.height>25_000_000:
            raise ValueError('문서 이미지 해상도가 너무 큽니다.')
        image=ImageOps.exif_transpose(source).convert('RGB')
    digest=hashlib.sha256(data).hexdigest()
    folder=Path(root)/'documents'/digest/'images';folder.mkdir(parents=True,exist_ok=True)
    original=folder.parent/'source-page-1.png';image.save(original,'PNG')
    result=recognize(image)
    blocks=[];figures=[];assets=[]
    failures=result.get('region_failures',[])
    errors=[f"MinerU {failure['kind']} region {failure['block_index']+1}: {failure['reason']}" for failure in failures]
    for raw in list_blocks(result['blocks']):
        kind=raw['type'];content=raw.get('content') or ''
        box=[float(v)*(image.width if i%2==0 else image.height) for i,v in enumerate(raw['bbox'])]
        if not all(math.isfinite(v) for v in box) or not(0<=box[0]<box[2]<=image.width and 0<=box[1]<box[3]<=image.height):
            raise ValueError('MinerU 이미지 영역 좌표가 올바르지 않습니다.')
        if kind=='table':
            table=parse_table(content,box)
            blocks.append({'kind':'table','html':table['html'],'text':table['text'],'table':table,'bbox':box})
        elif kind in {'image','chart','image_block'}:
            crop=image.crop(tuple(box));output=io.BytesIO();crop.save(output,'PNG');pixels=output.getvalue()
            sha=hashlib.sha256(pixels).hexdigest();number=len(figures)+1
            path=folder/f'figure-{number:03d}-{sha[:12]}.png';path.write_bytes(pixels)
            analysis=preserve(pixels)
            figure={'number':number,'label':f'그림 {number}','marker':f'[그림 {number} · {digest[:12]}]',
                'filename':path.name,'storagePath':str(path),'sha256':sha,'mimeType':'image/png',
                'width':crop.width,'height':crop.height,'pageNumber':1,'bboxPixels':box,
                'bboxNormalized':list(raw['bbox']),'bboxCoordinateSize':list(image.size),
                'matchMethod':'mineru_layout','analysis':analysis}
            figures.append(figure)
            assets.append({'kind':'attachment_document_image','filename':path.name,'storage_path':str(path),
                'mime_type':'image/png','sha256':sha,'width':crop.width,'height':crop.height,'analysis':analysis,'figure':figure})
            blocks.append({'kind':'picture','text':'','bbox':box,'figure':figure,'image':{'sha256':sha,'number':number,'filename':path.name}})
        elif content.strip():
            blocks.append({'kind':'text','text':content,'bbox':box,**text_structure(raw)})
        elif kind not in {'list','equation_block'}:
            errors.append('Empty MinerU '+kind+' region.')
    from .blocks import build
    document=build([{**b,'page_start':1,'page_end':1,'bbox_unit':'image_pixels','extraction_method':'mineru_ocr'} for b in blocks],filename=filename,source_digest=digest,page_count=1,page_basis='image')
    markup=document['text']
    return {'status':('partial' if markup else 'failed') if errors else 'complete','engine':'mineru',
        'requiresReview':bool(errors),'safePartial':not errors or bool(markup),
        'searchText':markup,'ocrText':'\n\n'.join(b['text'] for b in blocks if b['text']),
        'document':document,'blocks':document['blocks'],'figures':figures,'derived_assets':assets,'figure_contents':[],
        'sourceImage':str(original),'sourceDigest':digest,'width':image.width,'height':image.height,
        'errors':errors,'regionFailures':failures,'metrics':result.get('metrics',{})}
