"""Shared semantic serialization. HTML is a derived view, not an editable master."""
from __future__ import annotations
import base64
from html import escape
import hashlib
import io
import json
from pathlib import Path
import struct
from xml.etree import ElementTree as ET

import olefile

from .cells import column,workbook
from .graph import parse_graph
from .source_charts import source_charts
from .diagrams import slide_connections

NS={'office':'urn:oasis:names:tc:opendocument:xmlns:office:1.0','text':'urn:oasis:names:tc:opendocument:xmlns:text:1.0',
    'table':'urn:oasis:names:tc:opendocument:xmlns:table:1.0','draw':'urn:oasis:names:tc:opendocument:xmlns:drawing:1.0'}


def source_text(text):return str(text)


def chart_data(raw):
    if raw.get('schema'):return raw
    result={'schema':'libreoffice_chart','chartType':'','title':raw.get('title',''),'axes':raw.get('axes',[]),
            'series':[],'issues':[],'dataStatus':'unavailable','metadataStatus':'parsed'}
    if raw.get('api')=='chart1':
        matrix=raw.get('data') or [];rows=raw.get('rows') or [];columns=raw.get('columns') or []
        series=[{'type':'','fields':[{'role':'values-y','label':[columns[c]] if c<len(columns) else [],
                                    'data':[row[c] if c<len(row) else None for row in matrix]}]} for c in range(max(map(len,matrix),default=0))]
        categories=rows
    else:
        series=raw.get('series',[]);categories=next((a['categories'] for a in raw.get('axes',[]) if a.get('dimension')==0 and a.get('categories')),[])
    for index,item in enumerate(series):
        if item.get('type'):result['chartType']=item['type'].rsplit('.',1)[-1]
        fields=[];name=''
        for field in item.get('fields',[]):
            role={'values-y':'val','values-x':'xVal','values-size':'bubbleSize'}.get(field['role'])
            if not role:continue
            name=name or ''.join(str(v) for v in field.get('label') or [] if v is not None)
            vals=field.get('data') or []
            fields.append({'role':role,'sourceType':'native_chart_model','formula':field.get('reference'),
                'levels':[{'declaredCount':len(vals),'points':[{'index':str(i),'value':None if v is None else str(v),'cellState':'blank' if v is None else 'value'} for i,v in enumerate(vals)]}]})
        if categories:fields.insert(0,{'role':'cat','levels':[{'declaredCount':len(categories),'points':[{'index':str(i),'value':None if v is None else str(v),'cellState':'blank' if v is None else 'value'} for i,v in enumerate(categories)]}]})
        result['series'].append({'name':name,'fields':fields,'errorBars':item.get('errorBars',[])})
    if any(p['value'] is not None for s in result['series'] for f in s['fields'] if f['role']!='cat' for level in f['levels'] for p in level['points']):result['dataStatus']='parsed'
    return result


def selected_chart(item,folder,warnings):
    raw_path=(item.get('ole') or {}).get('path')
    if raw_path:
        path=Path(folder)/raw_path
        if path.is_file() and olefile.isOleFile(path):
            with olefile.OleFileIO(path) as storage:
                if storage.exists('Workbook'):
                    stream=storage.openstream('Workbook').read()
                    if len(stream)>=8 and struct.unpack_from('<H',stream,4)[0]==0x0680:
                        parsed=parse_graph(stream)
                        if parsed['dataStatus']!='parsed':warnings.append('MS Graph source records are incomplete: '+str(parsed['issues']))
                        return parsed
                    saved=source_charts(path.read_bytes())
                    if len(saved)==1 and saved[0]['dataStatus']=='parsed':return saved[0]
    if item.get('chart'):return chart_data(item['chart'])
    nested=item.get('embeddedDocument') or {}
    if nested.get('type')=='embedded-calc':
        sheets=nested['sheets'];active=nested.get('activeSheet')
        charts=[c['data'] for sheet in sheets if sheet['name']==active for c in sheet['charts'] if c.get('data')]
        if len(charts)==1:return chart_data(charts[0])
        if charts:warnings.append('Multiple charts in the embedded active sheet; selection requires review.')
    return None


def embedded_content(item,folder,warnings):
    nested=item.get('embeddedDocument') or {};kind=nested.get('type');output=[]
    if kind=='embedded-calc':
        active=nested.get('activeSheet');sheets=[s for s in nested['sheets'] if s['name']==active]
        if not sheets and nested['sheets']:warnings.append('Embedded workbook active sheet is unresolved.');return []
        for sheet in sheets:
            table={'rows':sheet['endRow']+1,'columns':sheet['endColumn']+1,'cells':[{'row':c['row'],'column':c['column'],'text':c['text']} for c in sheet['cells']]}
            if table['cells']:output.append({'kind':'table','table':table})
    elif kind=='embedded-writer':
        for block in nested['blocks']:
            if block.get('type')=='paragraph' and block.get('text'):output.append({'kind':'text','text':block['text']})
            elif block.get('type')=='table':
                output.append({'kind':'text','text':'\n'.join(c['text'] for c in block.get('cells',[]))})
    elif kind=='embedded-impress':
        for page in nested['slides']:
            for shape in page['shapes']:
                parsed=selected_chart(shape,folder,warnings)
                if parsed:output.append({'kind':'chart','chart':parsed})
                elif shape.get('text'):output.append({'kind':'text','text':shape['text']})
                if shape.get('table'):output.append({'kind':'table','table':shape['table']})
    return output


def chart_tables(chart):
    columns=[]
    for series in chart['series']:
        for field in series['fields']:
            levels=field.get('levels') or []
            if not levels:continue
            label=series.get('name') or '이름 미확인'
            if series.get('visibility')=='excluded':label='표시 제외: '+label
            columns.append((label+' · '+field['role'],{int(p['index']):p.get('value') for p in levels[0].get('points',[]) if str(p.get('index','')).isdigit()}))
    def grid(rows,caption,header=False):
        return {'rows':len(rows),'caption':caption,'cells':[{'row':r,'column':c,'text':'' if value is None else str(value),'header':bool(header and r==0)} for r,row in enumerate(rows) for c,value in enumerate(row)]}
    rows=[[label for label,_ in columns]]
    rows.extend([[points.get(index) for _,points in columns] for index in sorted({i for _,points in columns for i in points})])
    output=[grid(rows,chart.get('title',''),True)]
    for auxiliary in chart.get('auxiliarySeries',[]):
        rows=[]
        for key,value in auxiliary.items():
            if key=='fields':
                for field in value:
                    points=[p.get('value') for level in field.get('levels',[]) for p in level.get('points',[])]
                    rows.append([field['role'],'; '.join('' if p is None else str(p) for p in points)])
            elif value is not None and not isinstance(value,(dict,list)):rows.append([key,str(value)])
        output.append(grid(rows,auxiliary['record']+': '+str(auxiliary.get('parentName',''))))
    return output


def flat_table(node):
    t='{'+NS['table']+'}';rows=node.findall(t+'table-header-rows/'+t+'table-row')+node.findall(t+'table-row');cells=[];width=0
    for r,row in enumerate(rows):
        col=0
        for cell in row:
            repeat=int(cell.get(t+'number-columns-repeated','1'))
            if repeat>20000:raise ValueError('Unbounded repeated Office table cells.')
            for _ in range(repeat):
                if cell.tag==t+'table-cell':cells.append({'row':r,'column':col,'rowSpan':int(cell.get(t+'number-rows-spanned','1')),'columnSpan':int(cell.get(t+'number-columns-spanned','1')),
                    'text':'\n'.join(_plain(p) for p in cell.findall('text:p',NS))})
                col+=1
        width=max(width,col)
    return {'rows':len(rows),'columns':width,'cells':cells}


def _plain(node):
    if node.tag=='{'+NS['office']+'}binary-data':return ''
    return (node.text or '')+''.join(_plain(c)+(c.tail or '') for c in node)


def composed_picture(item,page,folder):
    """Render overlays inside the picture's visible bounds, retaining its bitmap.

    A text frame's envelope can cover most of a slide, including empty space.
    It must never enlarge a picture crop. Outside text remains a native block.
    """
    source=item['image'];box=item['bbox'];rect=(box['x'],box['y'],box['x']+box['width'],box['y']+box['height'])
    overlays=[]
    for other in page['shapes']:
        if other is item or not (other.get('text') or other.get('table')):continue
        b=other['bbox'];r=(b['x'],b['y'],b['x']+b['width'],b['y']+b['height'])
        if r[0]<rect[2] and r[2]>rect[0] and r[1]<rect[3] and r[3]>rect[1]:overlays.append(r)
    if not overlays or not (Path(folder)/'view.pdf').is_file():return source,{}
    import pymupdf
    with pymupdf.open(Path(folder)/'view.pdf') as pdf:
        screen=pdf[page['slide']-1];sx=screen.rect.width/page['width'];sy=screen.rect.height/page['height']
        clip=pymupdf.Rect(rect[0]*sx,rect[1]*sy,rect[2]*sx,rect[3]*sy)&screen.rect
        if clip.is_empty:return source,{}
        file='composed-'+str(page['slide'])+'-'+item['path'].replace('.','-')+'.png'
        screen.get_pixmap(matrix=pymupdf.Matrix(2,2),clip=clip,alpha=False).save(Path(folder)/file)
    return file,{'originalPath':str(Path(folder)/source),'matchMethod':'libreoffice_composed_region',
                 'bboxPdfPoints':list(clip),'composedObjects':len(overlays)+1}


def serialize(native,folder,data,filename):
    folder=Path(folder);blocks=[];figures=[];tables=[];charts=[];unlocated=[];warnings=list(native.get('warnings',[]))
    from .blocks import normalize_table,table_text,build
    def add(value,kind='text',location=None,**extra):
        if kind=='separator':return None
        loc=location or {};item={'text':value,'kind':kind,'source_location':loc,'images':[],**extra}
        item.update(slide_number=loc.get('slide_number'),sheet_name=loc.get('sheet_name'))
        if item.get('table') is not None:
            item['table']=normalize_table(item['table']);item['text']=table_text(item['table']);item['kind']='table'
        elif kind=='figure':
            figure=next((f for f in figures if f['placeholder']==value),None)
            if figure:item.update(text='',kind='figure',image={'number':figure['number'],'sha256':hashlib.sha256(Path(figure['path']).read_bytes()).hexdigest(),'filename':figure['name']},images=[figure])
        blocks.append(item);return item
    def image(path,location,**meta):
        source=folder/path
        if not source.is_file():warnings.append('Missing Office image: '+path);return ''
        number=len(figures)+1;token=f'[[SOURCE_FIGURE_{number}]]'
        figure={'number':number,'path':str(source),'placeholder':token,'name':source.name,'location':str(location),
                'source_location':location,'matchMethod':'libreoffice_native_image',**meta}
        figures.append(figure);return token
    def add_chart(chart,location):
        if chart.get('sourceSheet'):location={**location,'embedded_locations':[{'sheet_name':chart['sourceSheet'],'placement_kind':'chart_sheet'}]}
        context={'id':hashlib.sha256(data).hexdigest()[:16]+':chart:'+str(len(charts)),
                 'dataStatus':chart['dataStatus'],'metadataStatus':chart.get('metadataStatus','parsed'),'data':chart,'source_location':location,'metadataText':chart.get('title','')}
        charts.append(context)
        for table in chart_tables(chart):add('', 'table',location,table=table,chart_context=context)
    def add_part(part,location):
        if part['kind']=='chart':add_chart(part['chart'],location)
        else:add(part.get('text',''),part['kind'],location,**({'table':part['table']} if part.get('table') else {}))
    if native['type']=='writer':
        root=ET.parse(folder/'structure.fodt').getroot();body=root.find('office:body/office:text',NS)
        object_map={o['name']:o for o in native.get('objects',[])}
        counter=0;seen_objects=set()
        def inline(node):
            if node.tag=='{'+NS['draw']+'}frame':
                name=node.get('{'+NS['draw']+'}name','');obj=object_map.get(name,{})
                if obj:seen_objects.add(name)
                parsed=selected_chart(obj,folder,warnings)
                if parsed:return [('chart',parsed)]
                nested=embedded_content(obj,folder,warnings)
                if nested:return [('embedded',part) for part in nested]
            if node.tag=='{'+NS['draw']+'}image':
                binary=node.find('office:binary-data',NS)
                if binary is not None and binary.text:
                    blob=base64.b64decode(binary.text);suffix='.png' if blob.startswith(b'\x89PNG') else '.jpg' if blob.startswith(b'\xff\xd8') else None
                    if suffix:
                        name='inline-'+hashlib.sha256(blob).hexdigest()[:16]+suffix;(folder/name).write_bytes(blob)
                        return [('figure',image(name,{'paragraph_index':counter}))]
                return []
            if node.tag=='{'+NS['office']+'}binary-data':return []
            if node.tag=='{'+NS['text']+'}s':return [('text',' '*int(node.get('{'+NS['text']+'}c','1')))]
            if node.tag=='{'+NS['text']+'}line-break':return [('text','\n')]
            parts=[('text',node.text or '')]
            for child in node:parts.extend(inline(child));parts.append(('text',child.tail or ''))
            return parts
        def walk(node):
            nonlocal counter
            if node.tag=='{'+NS['table']+'}table':
                table=flat_table(node);tables.append(table);add('', 'table',{'table_index':len(tables)},table=table)
                for pic in node.findall('.//draw:image',NS):
                    for kind,value in inline(pic):
                        if value:add(value,kind,{'table_index':len(tables)})
                return
            if node.tag in ('{'+NS['text']+'}p','{'+NS['text']+'}h'):
                counter+=1;pending=''
                for kind,value in inline(node):
                    if kind=='text':pending+=value;continue
                    if pending.strip():add(pending,'text',{'paragraph_index':counter})
                    pending=''
                    if kind=='chart':add_chart(value,{'paragraph_index':counter})
                    elif kind=='embedded':add_part(value,{'paragraph_index':counter})
                    elif value:add(value,kind,{'paragraph_index':counter})
                if pending.strip():add(pending,'text',{'paragraph_index':counter})
                return
            for child in node:walk(child)
        if body is not None:walk(body)
        for name,obj in object_map.items():
            if name in seen_objects:continue
            parsed=selected_chart(obj,folder,warnings)
            if parsed:
                unlocated.append({'data':parsed,'source_location':{'object_name':name},'placementStatus':'unresolved'})
                warnings.append('Embedded chart has no resolved body placement: '+name)
        for header in native.get('headersFooters',[]):add(source_text(header['text']),'text',{'header_footer':header['kind']})
    elif native['type']=='impress':
        for page in native['slides']:
            location={'slide_number':page['slide']};add(f'<slide number="{page["slide"]}">','separator',location)
            for item in page['shapes']:
                loc={**location,'shape_path':item['path'],'bbox':item['bbox']};parsed=selected_chart(item,folder,warnings)
                nested=embedded_content(item,folder,warnings) if not parsed else []
                if parsed:add_chart(parsed,loc)
                elif nested:
                    for part in nested:add_part(part,loc)
                elif item.get('image'):
                    file,composed=composed_picture(item,page,folder)
                    markup=image(file,loc,bbox=item['bbox'],slide_number=page['slide'],**composed)
                    if markup:add(markup,'figure',loc)
                if item.get('table'):
                    tables.append(item['table']);add('', 'table',loc,table=item['table'])
                elif item.get('text'):add(source_text(item['text']),'text',loc)
            connections,issues=slide_connections(page);warnings.extend(issues)
            for connection in connections:
                loc={**location,'shape_path':connection['shape_path'],'bbox':connection['bbox'],'diagram_connection':connection['metadata']}
                add(source_text(connection['text']),'connection',loc,connection=connection['metadata'])
            add('</slide>','separator',location)
    else:
        original=workbook(data,filename,native)
        saved_charts=source_charts(data,active_only=False) if Path(filename).suffix.lower()=='.xls' else []
        for sheet,typed in zip(native['sheets'],original['sheets']):
            location={'sheet_name':sheet['name']};add(source_text('시트: '+sheet['name']),'text',location)
            cells={(row['row']-1,ordc):value for row in typed['rows'] for name,value in row['cells'].items() for ordc in [_column_index(name)]}
            covered=set();merges={}
            for merge in sheet['merges']:
                r,c=merge['startRow'],merge['startColumn'];merges[r,c]=(merge['endRow']-r+1,merge['endColumn']-c+1)
                covered.update((rr,cc) for rr in range(r,merge['endRow']+1) for cc in range(c,merge['endColumn']+1) if (rr,cc)!=(r,c))
            height=sheet['endRow']+1;width=sheet['endColumn']+1
            table={'rows':height,'columns':width,'cells':[],'sheet_name':sheet['name']}
            for r in range(height):
                for c in range(width):
                    if (r,c) in covered:continue
                    rs,cs=merges.get((r,c),(1,1));value=cells.get((r,c),{})
                    table['cells'].append({'row':r,'column':c,'rowSpan':rs,'columnSpan':cs,'text':value.get('display','')})
            tables.append(table);add('', 'table',location,table=table)
            for chart in sheet['charts']:
                if chart.get('data'):
                    candidates=[c for c in saved_charts if c['sourceSheet']==sheet['name'] and c['dataStatus']=='parsed']
                    parsed=candidates[0] if len(candidates)==1 and len(sheet['charts'])==1 else chart_data(chart['data'])
                    add_chart(parsed,{**location,'chart_name':chart['name']})
            for item in sheet['drawings']:
                if item.get('chart'):continue # Already emitted by XTableChartsSupplier.
                parsed=selected_chart(item,folder,warnings)
                if parsed:add_chart(parsed,{**location,'shape_path':item['path']})
                elif item.get('embeddedDocument'):
                    for part in embedded_content(item,folder,warnings):add_part(part,location)
                elif item.get('image'):
                    markup=image(item['image'],{**location,'shape_path':item['path']},bbox=item['bbox'])
                    if markup:add(markup,'figure',location)
        native['workbook']=original
    document=build(blocks,filename=filename,source_digest=hashlib.sha256(data).hexdigest())
    # The normalized blocks themselves are the master; there is no flow HTML.
    return {'text':document['text'],'document':document,'blocks':document['blocks'],'tables':tables,'figures':figures,
            'chart_contexts':charts,'unlocated_chart_contexts':unlocated,'warnings':list(dict.fromkeys(warnings))}


def _column_index(name):
    value=0
    for char in name:value=value*26+ord(char)-64
    return value-1
