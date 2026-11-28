"""Transcribe text/tables in embedded bitmaps without generating image descriptions."""
from copy import deepcopy
from pathlib import Path
import json
from PIL import Image,ImageOps
from .blocks import build,normalize,table_from_html
from .runtime import file_lock

VERSION=1


def enrich(document,figures,root,recognize):
    document=normalize(document)
    by_hash={f['sha256']:f for f in figures}
    analyses={};output=[];existing={b.get('parent_image_sha256') for b in document['blocks'] if b.get('parent_image_sha256')}
    for source in document['blocks']:
        block=deepcopy(source)
        if block.get('table'):
            for cell in block['table']['cells']:
                if cell.get('blocks'):
                    nested,_=enrich(build(cell['blocks']),figures,root,recognize);cell['blocks']=nested['blocks']
        output.append(block)
        if block['kind']!='figure':continue
        digest=block['image'].get('sha256');figure=by_hash.get(digest)
        if not figure:raise ValueError('Embedded image source is missing')
        if digest in existing:continue
        cache=Path(root)/'documents'/digest/f'embedded-ocr-v{VERSION}.json'
        with file_lock(cache.with_suffix('.lock')):
            try:result=json.loads(cache.read_text())
            except FileNotFoundError:
                with Image.open(figure['storage_path']) as image:result=recognize(ImageOps.exif_transpose(image).convert('RGB'))
                cache.parent.mkdir(parents=True,exist_ok=True)
                temporary=cache.with_suffix('.tmp');temporary.write_text(json.dumps(result,ensure_ascii=False));temporary.replace(cache)
        analyses[digest]=result
        for index,raw in enumerate(result['blocks']):
            value=str(raw.get('content') or '')
            if raw['type'] in {'image','chart','image_block'} or not value.strip():continue
            item={k:deepcopy(block[k]) for k in ('page_start','page_end','slide_number','sheet_name','source_location') if k in block}
            item.update(id=block['id']+f':ocr:{index}',kind='text',text=value,origin='extracted',extraction_method='mineru_embedded_ocr',parent_image_sha256=digest,
                        bbox=raw.get('bbox'),bbox_unit='image_normalized')
            if raw['type']=='table':item.update(kind='table',table=table_from_html(value))
            output.append(item)
    meta={k:v for k,v in document.items() if k not in {'blocks','text','version','content_format','filename','sha256','format'}}
    return build(output,filename=document['filename'],source_digest=document['sha256'],format_name=document['format'],**meta),analyses
