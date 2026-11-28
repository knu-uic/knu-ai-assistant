"""Tiptap JSON <-> canonical blocks; no HTML round trip for administrator edits."""
from copy import deepcopy
from .blocks import build,normalize,normalize_table,LOCATION_KEYS,walk,table_text


def _inline(text):
    parts=str(text).split('\n');output=[]
    for i,part in enumerate(parts):
        if i:output.append({'type':'hardBreak'})
        if part:output.append({'type':'text','text':part})
    return output


def to_editor(document):
    document=normalize(document)
    def node(block):
        source={k:deepcopy(block[k]) for k in LOCATION_KEYS if k in block}
        attrs={'block_id':block['id'],'source':source}
        if block['kind']=='figure':return {'type':'sourceImage','attrs':{**attrs,'image':block.get('image',{})}}
        if block.get('table'):
            rows=[]
            for r in range(block['table']['rows']):
                cells=[]
                for cell in sorted((c for c in block['table']['cells'] if c['row']==r),key=lambda c:c['column']):
                    content=[node(child) for child in cell.get('blocks',[])] or [{'type':'paragraph','content':_inline(cell.get('text',''))}]
                    cells.append({'type':'tableHeader' if cell.get('header') else 'tableCell','attrs':{'rowspan':cell.get('rowspan',1),'colspan':cell.get('colspan',1)},'content':content})
                rows.append({'type':'tableRow','content':cells})
            return {'type':'table','attrs':attrs,'content':rows}
        value=deepcopy(block.get('rich_text')) or {'type':'paragraph','content':_inline(block.get('text',''))}
        value['attrs']={**value.get('attrs',{}),**attrs};return value
    return {'type':'doc','content':[node(b) for b in document['blocks']] or [{'type':'paragraph'}]}


def from_editor(editor,original):
    original=normalize(original);known={b['id']:b for b in walk(original['blocks'])}
    valid_images={str(b.get('image',{}).get('sha256')):b['image'] for b in walk(original['blocks']) if b['kind']=='figure'}
    def text(node):
        if node.get('type')=='text':return str(node.get('text',''))
        if node.get('type')=='hardBreak':return '\n'
        return ''.join(text(child) for child in node.get('content',[]))
    def nodes(items):
        result=[]
        for item in items:
            if not isinstance(item,dict):raise ValueError('Invalid editor node')
            kind=item.get('type');attrs=item.get('attrs') or {};old=known.get(attrs.get('block_id')) or {}
            base={k:deepcopy(old[k]) for k in LOCATION_KEYS if k in old}
            base.update(id=old.get('id'),origin=old.get('origin','edited'))
            if kind=='sourceImage':
                raw=attrs.get('image') or {};image=valid_images.get(str(raw.get('sha256')))
                if image is None:raise ValueError('Image does not belong to the source document')
                result.append({**base,'kind':'figure','text':'','image':deepcopy(image)})
            elif kind=='table':
                cells=[];occupied=set();rows=item.get('content') or []
                for r,row in enumerate(rows):
                    c=0
                    for cell in row.get('content',[]):
                        while (r,c) in occupied:c+=1
                        if cell.get('type') not in {'tableCell','tableHeader'}:raise ValueError('Invalid editor table cell')
                        ca=cell.get('attrs') or {};rs=int(ca.get('rowspan',1));cs=int(ca.get('colspan',1))
                        if min(rs,cs)<1 or r+rs>len(rows) or cs>1000:raise ValueError('Invalid editor merged cell')
                        children=nodes(cell.get('content') or [])
                        cells.append({'row':r,'column':c,'rowspan':rs,'colspan':cs,'header':cell['type']=='tableHeader',
                                      'text':'\n'.join(b.get('text','') for b in children),'blocks':children})
                        occupied.update((rr,cc) for rr in range(r,r+rs) for cc in range(c,c+cs));c+=cs
                table=normalize_table({'rows':len(rows),'cells':cells,'caption':(old.get('table') or {}).get('caption','')})
                result.append({**base,'kind':'table','table':table,'text':table_text(table)})
            elif kind in {'paragraph','heading','blockquote','bulletList','orderedList','listItem','codeBlock','horizontalRule'}:
                value=deepcopy(item);value.pop('attrs',None)
                if item.get('attrs',{}).get('level'):value['attrs']={'level':item['attrs']['level']}
                result.append({**base,'kind':'text','text':text(item),'rich_text':value})
            else:raise ValueError('Unsupported editor block: '+str(kind))
        return result
    if not isinstance(editor,dict) or editor.get('type')!='doc':raise ValueError('Expected editor document JSON')
    metadata={k:deepcopy(v) for k,v in original.items() if k not in {'filename','sha256','format','blocks','text','version','content_format'}}
    result=build(nodes(editor.get('content') or []),filename=original.get('filename',''),source_digest=original.get('sha256'),format_name=original.get('format'),**metadata)
    for block in walk(result['blocks']):
        old=known.get(block['id'])
        if old and block['text']!=old['text']:block['origin']='edited';block['extraction_method']='admin_edit'
    return result
