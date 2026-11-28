"""Canonical document blocks. HTML exists only inside standard tables or views."""
from copy import deepcopy
from hashlib import sha256
from html import escape
from pathlib import Path
import math,re

VERSION=3
LOCATION_KEYS=('page_start','page_end','slide_number','sheet_name','cell_range','source_location','bbox','bbox_unit','extraction_method','atomic_group','chart_context','parent_image_sha256')


def table_html(table, *, images=False):
    rows=int(table.get('rows',0))
    output=['<table>']
    if table.get('caption'):output.append('<caption>'+escape(str(table['caption']),quote=False)+'</caption>')
    for row in range(rows):
        output.append(table_row_html(table,row,images=images))
    return ''.join(output)+'</table>'


def table_row_html(table,row,*,images=False):
    output=['<tr>']
    cells=table.get('cells') or []
    for cell in sorted((c for c in cells if c['row']==row),key=lambda c:c['column']):
        tag='th' if cell.get('header') else 'td'
        attrs=''.join(f' {key}="{int(cell[key])}"' for key in ('rowspan','colspan') if int(cell.get(key,1))>1)
        value=escape(str(cell.get('text','')),quote=False).replace('\n','<br>')
        if cell.get('blocks'):
            value='<br>'.join(table_html(child['table'],images=images) if child.get('table') else escape(answer_text(child,images=images),quote=False).replace('\n','<br>') for child in cell['blocks'])
        output.append(f'<{tag}{attrs}>{value}</{tag}>')
    output.append('</tr>')
    return ''.join(output)


def normalize_table(table):
    table=deepcopy(table);cells=[];occupied=set()
    rows=int(table.get('rows',table.get('rowCount',0)));cols=int(table.get('cols',table.get('columns',table.get('columnCount',0))))
    for raw in table.get('cells') or []:
        cell={**raw,'row':int(raw['row']),'column':int(raw['column']),
              'rowspan':int(raw.get('rowspan',raw.get('rowSpan',1))),
              'colspan':int(raw.get('colspan',raw.get('columnSpan',raw.get('colSpan',1)))),'text':str(raw.get('text',''))}
        for key in ('rowSpan','columnSpan','colSpan'):cell.pop(key,None)
        r,c,rs,cs=cell['row'],cell['column'],cell['rowspan'],cell['colspan']
        if min(r,c)<0 or min(rs,cs)<1 or rs>10000 or cs>10000:raise ValueError('Invalid table cell range')
        for rr in range(r,r+rs):
            for cc in range(c,c+cs):
                if (rr,cc) in occupied:raise ValueError('Overlapping table cells')
                occupied.add((rr,cc))
        rows=max(rows,r+rs);cols=max(cols,c+cs);cells.append(cell)
    if rows>100000 or cols>10000:raise ValueError('Table exceeds document limits')
    table.update(rows=rows,cols=cols,cells=cells)
    table['html']=table_html(table)
    return table


def table_from_html(markup):
    """Standard HTML tables from third-party extractors/old records only."""
    from bs4 import BeautifulSoup
    soup=BeautifulSoup(markup,'html.parser')
    if soup.find(['script','style','iframe','object','embed']):raise ValueError('Executable table content')
    node=soup.find('table')
    if node is None:raise ValueError('Missing table')
    rows=node.find_all('tr',recursive=False)
    if not rows:rows=[tr for tr in node.find_all('tr') if tr.find_parent('table') is node]
    occupied=set();cells=[]
    for r,tr in enumerate(rows):
        c=0
        for td in tr.find_all(['td','th'],recursive=False):
            while (r,c) in occupied:c+=1
            rs=int(td.get('rowspan',1));cs=int(td.get('colspan',1))
            if min(rs,cs)<1 or max(rs,cs)>10000:raise ValueError('Invalid table span')
            cells.append({'row':r,'column':c,'rowspan':rs,'colspan':cs,'header':td.name=='th','text':td.get_text(' ',strip=True)})
            occupied.update((rr,cc) for rr in range(r,r+rs) for cc in range(c,c+cs));c+=cs
    return normalize_table({'rows':len(rows),'cells':cells,'caption':node.caption.get_text(' ',strip=True) if node.caption else ''})


def table_rows(table):
    grid={}
    for cell in table.get('cells') or []:
        for r in range(cell['row'],cell['row']+cell.get('rowspan',1)):
            for c in range(cell['column'],cell['column']+cell.get('colspan',1)):grid[r,c]=cell
    lines=[]
    for r in range(table.get('rows',0)):
        seen=set();values=[]
        for c in range(table.get('cols',0)):
            cell=grid.get((r,c))
            if cell is None or id(cell) in seen:continue
            seen.add(id(cell));values.append(cell.get('text',''))
        lines.append('; '.join(values))
    return lines


def table_text(table):return '\n'.join(([table['caption']] if table.get('caption') else [])+table_rows(table))


def build(blocks,*,filename='',source_digest=None,format_name=None,**metadata):
    identity=source_digest or sha256((filename+repr(blocks)).encode()).hexdigest();result=[];position=0;seen=set()
    for raw in blocks:
        item=deepcopy(raw);kind=item.get('kind','text')
        if kind=='separator':continue
        item['kind']='figure' if kind in {'picture','image'} else kind
        item.setdefault('page_start',None);item.setdefault('page_end',None)
        if item.get('table') is not None:
            item['table']=normalize_table(item['table']);item['kind']='table'
            for cell in item['table']['cells']:
                if cell.get('blocks'):
                    child_digest=sha256(f"{identity}:{len(result)}:{cell['row']}:{cell['column']}".encode()).hexdigest()
                    cell['blocks']=build(cell['blocks'],source_digest=child_digest)['blocks']
                    cell['text']='\n'.join(b['text'] for b in cell['blocks'] if b['text'])
            item['table']=normalize_table(item['table']);item['text']=table_text(item['table'])
        else:item['text']=str(item.get('text') or '')
        if item['kind']=='figure':item['text']='';item.setdefault('image',{})
        identifier=str(item.get('id') or f'{identity[:16]}:{len(result)}')
        if identifier in seen:identifier=f'{identity[:16]}:{len(result)}'
        seen.add(identifier);item.update(id=identifier,order=len(result),origin=item.get('origin','extracted'))
        value=item['text']
        if value and any(b['text'] for b in result):position+=2
        item['start']=position;item['end']=position+len(value)
        position+=len(value)
        result.append(item)
    doc={'version':VERSION,'content_format':'blocks','filename':filename,'sha256':source_digest,
         'format':format_name or Path(filename).suffix.lstrip('.').lower(),**metadata,'blocks':result}
    doc['text']='\n\n'.join(b['text'] for b in result if b['text'])
    # Offsets refer to this plain search projection, never HTML tag positions.
    return doc


def normalize(document):
    if document.get('version')!=VERSION or document.get('content_format')!='blocks':
        raise ValueError('Unsupported document format; re-extract the source file')
    meta={k:v for k,v in document.items() if k not in {'version','content_format','filename','sha256','format','blocks','text'}}
    return build(document['blocks'],filename=document.get('filename',''),source_digest=document.get('sha256'),format_name=document.get('format'),**meta)


def answer_text(block,*,images=True):
    if block.get('table') is not None:return table_html(block['table'],images=images)
    if block.get('kind')=='figure':
        image=block.get('image') or {};aid=image.get('asset_id')
        return f'[그림:{aid}]' if images and aid else ''
    return block.get('text','')


def render(document):
    """A disposable standard HTML view; never parse this back for ingestion."""
    output=[]
    for block in normalize(document)['blocks']:
        attrs=f' data-block-id="{escape(block["id"],quote=True)}"'
        if block.get('table') is not None:output.append(block['table']['html'].replace('<table>',f'<table{attrs}>',1))
        elif block['kind']=='figure':
            image=block.get('image') or {};aid=image.get('asset_id');label=escape(str(image.get('label') or '원본 이미지'))
            output.append(f'<div{attrs} data-image-sha256="{image.get("sha256","")}">'+(f'<img src="/api/notice-assets/{int(aid)}/content" alt="{label}">' if aid else label)+'</div>')
        else:output.append(f'<p{attrs}>'+escape(block['text'],quote=False).replace('\n','<br>')+'</p>')
    return '\n'.join(output)


def from_native_hwp(nodes,digest,figures=(),chart_text=None):
    """Adapt rhwp objects without serializing a document to HTML first."""
    output=[];number=0;by_number={int(f['number']):f for f in figures if f.get('number')}
    def adapt(items):
        nonlocal number
        result=[]
        for node in items:
            kind=node.get('type');source=deepcopy(node.get('source') or {})
            base={'source_location':source,'page_start':source.get('page_start'),'page_end':source.get('page_end'),'origin':'extracted'}
            if kind=='table':
                cells=[]
                for cell in node.get('cells') or []:
                    children=adapt(cell.get('blocks') or [])
                    cells.append({'row':cell['row'],'column':cell['column'],'rowspan':cell.get('rowSpan',1),'colspan':cell.get('columnSpan',1),
                        'text':'\n'.join(b.get('text','') if not b.get('table') else table_text(b['table']) for b in children if b['kind']!='figure'),
                        'blocks':children,'source_location':cell.get('source')})
                result.append({**base,'kind':'table','table':normalize_table({'rows':node.get('rows',0),'cols':node.get('columns',0),'cells':cells})})
            elif kind=='image_reference':
                number+=1;figure=deepcopy(by_number.get(number) or {})
                image={**figure,**(node.get('image_asset') or {}),'number':number,'binary_id':node.get('binaryId')}
                for key in ('analysis','marker','storagePath','storage_path','path'):image.pop(key,None)
                result.append({**base,'kind':'figure','image':image})
            elif kind=='chart':
                result.append({**base,'kind':'chart','text':chart_text(node) if chart_text else str(node.get('text') or ''),'chart_context':deepcopy(node)})
            elif kind in {'paragraph','equation','link'}:
                value=node.get('text') or node.get('url') or ''
                if value:result.append({**base,'kind':'text','text':value})
            elif kind in {'embedded_object','unsupported_control'}:
                result.append({**base,'kind':'embedded_object','text':'삽입 개체: 추출되지 않은 원본 개체','source_object':deepcopy(node)})
        return result
    return adapt(nodes)


def walk(blocks):
    for block in blocks:
        yield block
        for cell in (block.get('table') or {}).get('cells',[]):
            yield from walk(cell.get('blocks') or [])
