"""Preserve source cell types/caches that Calc may normalize on import.

LibreOffice owns document/layout parsing. This small source audit reads only
OOXML cell values or BIFF value/cache records; it never evaluates formulas.
"""
from datetime import datetime,timedelta
import io
import math
from pathlib import Path
import struct
import zipfile
from xml.etree import ElementTree as ET
import olefile

S='{http://schemas.openxmlformats.org/spreadsheetml/2006/main}'
R='{http://schemas.openxmlformats.org/officeDocument/2006/relationships}'


def column(index):
    result=''
    while index>=0:result=chr(65+index%26)+result;index=index//26-1
    return result


def audit(data,filename):
    suffix=Path(filename).suffix.lower()
    if suffix=='.xlsx':return _xlsx(data)
    if suffix=='.xls':return _xls(data)
    return {},False


def _xlsx(data):
    from posixpath import normpath
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        if sum(i.file_size for i in archive.infolist())>512*1024**2:raise ValueError('Expanded Office source exceeds 512 MiB.')
        workbook=ET.fromstring(archive.read('xl/workbook.xml'));date1904=(workbook.find(S+'workbookPr') is not None and workbook.find(S+'workbookPr').get('date1904') in ('1','true'))
        rels={r.get('Id'):r.get('Target') for r in ET.fromstring(archive.read('xl/_rels/workbook.xml.rels'))}
        shared=[]
        if 'xl/sharedStrings.xml' in archive.namelist():
            shared=[''.join(t.text or '' for t in item.iter(S+'t')) for item in ET.fromstring(archive.read('xl/sharedStrings.xml'))]
        sheets={}
        for sheet in workbook.find(S+'sheets'):
            target=rels.get(sheet.get(R+'id'),'');path=target.lstrip('/') if target.startswith('/') else normpath('xl/'+target)
            if not path.startswith('xl/') or path not in archive.namelist():continue
            cells={}
            for c in ET.fromstring(archive.read(path)).iter(S+'c'):
                address=c.get('r');typ=c.get('t','n');value=c.findtext(S+'v');formula=c.findtext(S+'f')
                if value is None and typ not in ('inlineStr',):
                    cells[address]={'value':None,'type':'blank','formula':formula,'missing_cache':formula is not None};continue
                if typ=='s':value=shared[int(value)];typ='string'
                elif typ=='inlineStr':value=''.join(t.text or '' for t in c.iter(S+'t'));typ='string'
                elif typ=='str':typ='string'
                elif typ=='b':value=value in ('1','true');typ='boolean'
                elif typ=='e':typ='error'
                elif typ=='d':typ='date'
                else:value=float(value) if value is not None else None;typ='numeric'
                cells[address]={'value':value,'type':typ,'formula':formula,'missing_cache':False}
            sheets[sheet.get('name')]=cells
        return sheets,date1904


def _records(data,start=0,end=None):
    end=len(data) if end is None else end
    while start+4<=end:
        sid,size=struct.unpack_from('<HH',data,start);stop=start+4+size
        if stop>end:raise ValueError('Truncated BIFF source cell record.')
        yield start,sid,data[start+4:stop]
        start=stop


def _xls(data):
    with olefile.OleFileIO(io.BytesIO(data)) as storage:
        name='Workbook' if storage.exists('Workbook') else 'Book';stream=storage.openstream(name).read()
    date1904=False;bounds=[]
    for _,sid,raw in _records(stream):
        if sid==0x22 and len(raw)>=2:date1904=bool(struct.unpack_from('<H',raw)[0])
        if sid==0x85 and len(raw)>=8:
            count=raw[6];wide=raw[7]&1
            text=raw[8:8+count*(2 if wide else 1)].decode('utf-16-le' if wide else 'latin1')
            bounds.append((struct.unpack_from('<I',raw)[0],text))
        if sid==0x0a:break
    output={}
    for start,name in bounds:
        cells={};depth=0;pending=None
        for _,sid,raw in _records(stream,start):
            if sid in (0x809,0x409,0x209,0x9):depth+=1
            if sid==0x0a:
                depth-=1
                if depth==0:break
            if depth!=1:continue
            if sid==0x207 and pending is not None:
                # Cached string results are optional. Never replace them with a recalculated value.
                if len(raw)<3:raise ValueError('Truncated BIFF cached string.')
                size=struct.unpack_from('<H',raw)[0];flags=raw[2];offset=3
                if flags&8:offset+=2
                if flags&4:offset+=4
                needed=size*(2 if flags&1 else 1)
                if offset+needed>len(raw):raise ValueError('Continued BIFF formula string cache is unsupported; no recalculation fallback.')
                cells[pending]['value']=raw[offset:offset+needed].decode('utf-16-le' if flags&1 else 'latin1');cells[pending]['type']='string';pending=None
            if sid not in (0x205,0x6):continue
            if len(raw)<8:raise ValueError('Truncated BIFF typed cell.')
            row,col=struct.unpack_from('<HH',raw);address=f'{column(col)}{row+1}'
            if sid==0x205:
                cells[address]={'type':'error' if raw[7] else 'boolean','value':raw[6] if raw[7] else bool(raw[6]),'literal':True};continue
            if len(raw)<14:raise ValueError('Truncated BIFF formula result.')
            cache=raw[6:14]
            if cache[6:8]==b'\xff\xff':
                kind=cache[0]
                if kind==0:typ,value='string',None;pending=address
                elif kind==1:typ,value='boolean',bool(cache[2])
                elif kind==2:typ,value='error',cache[2]
                elif kind==3:typ,value='blank',None
                else:raise ValueError('Unknown BIFF cached formula value type.')
            else:typ,value='numeric',struct.unpack('<d',cache)[0]
            cells[address]={'type':typ,'value':value,'missing_cache':False}
        if pending is not None:raise ValueError('BIFF cached string result is missing.')
        output[name]=cells
    return output,date1904


def workbook(data,filename,native):
    source,date1904=audit(data,filename);sheets=[]
    for sheet in native['sheets']:
        rows={}
        for c in sheet['cells']:
            address=f'{column(c["column"])}{c["row"]+1}';saved=source.get(sheet['name'],{}).get(address)
            formula=c['formula'].lstrip('=') if c['unoType']=='formula' else None
            typ={'text':'string','boolean':'boolean','date':'date','time':'numeric','number':'numeric','blank':'blank','formula':'numeric'}[c['kind']]
            value=c['text'] if typ=='string' else c['numericValue']
            display=c['text']
            if saved:
                typ,value=saved['type'],saved['value']
                if 'formula' in saved:formula=saved['formula']
                if saved.get('literal'):formula=None
                if c['kind']=='date' and typ=='numeric' and value is not None:
                    base=datetime(1904,1,1) if date1904 else datetime(1899,12,30)
                    value=(base+timedelta(days=value)).isoformat(timespec='minutes');typ='date'
                if value is None:display=''
                elif typ=='boolean':display='TRUE' if value else 'FALSE'
                elif typ=='numeric' and value==c['numericValue']:display=c['text']
                elif typ=='date' and c['kind']=='date':display=c['text']
                else:display=str(value)
            elif typ=='date':
                value=(datetime(1899,12,30)+timedelta(days=c['numericValue'])).isoformat(timespec='minutes')
            elif typ=='boolean':value=bool(value)
            if isinstance(value,float) and not math.isfinite(value):raise ValueError('Non-finite original Excel cell.')
            if saved and saved.get('missing_cache'):typ='missing_formula_cache'
            rows.setdefault(c['row']+1,{})[column(c['column'])]={'type':typ,'value':value,'display':display,'formula':formula,'number_format':c['format']}
        merged_ranges=[{'row_start':m['startRow']+1,'row_end':m['endRow']+1,
                        'column_start':column(m['startColumn']),'column_end':column(m['endColumn'])} for m in sheet['merges']]
        sheets.append({'name':sheet['name'],'hidden':not sheet['visible'],
                       'last_column':sheet['endColumn']+1,'merged_ranges':merged_ranges,
                       'rows':[{'row':r,'cells':cells} for r,cells in sorted(rows.items())], 'merges':sheet['merges']})
    return {'version':1,'engine':'libreoffice-uno','formula_policy':'stored_cache_only; no recalculation','sheets':sheets}
