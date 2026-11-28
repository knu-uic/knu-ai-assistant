"""Saved MS-XLS chart substreams, independent of MS-OGRAPH and HWP.

MS-XLS §§2.2.3.2 (SIIndex cache columns follow Series order), 2.4.29
(BRAI ids: 1 is X on scatter/bubble, 2 is Y), 2.4.252 (Series).
The source cache supplies values; no formula evaluation or external fetch.
https://learn.microsoft.com/en-us/openspecs/office_file_formats/ms-xls/e21d24e4-e71f-4fdc-8107-7f0d6a6efa6a
"""
import math
import struct
from decimal import Decimal, InvalidOperation

TYPES = {0x1017:'Bar', 0x1018:'Line', 0x1019:'Pie', 0x101a:'Area',
         0x101b:'Scatter', 0x103e:'Radar', 0x103f:'Surf',
         0x1040:'RadarArea', 0x1061:'BopPop'}


def _u16(raw, offset=0):
    return struct.unpack_from('<H', raw, offset)[0]


def _string(raw, offset, short=False):
    count = raw[offset] if short else _u16(raw, offset)
    offset += 1 if short else 2
    flags = raw[offset]; offset += 1
    if flags & ~1:
        raise ValueError('Unsupported BIFF chart string flags')
    size = count * (2 if flags & 1 else 1)
    value = raw[offset:offset+size]
    if len(value) != size:
        raise ValueError('Truncated chart string')
    return value.decode('utf-16-le' if flags & 1 else 'latin-1')


def parse_biff_chart(data, references=None):
    out = {'schema':'xls_biff', 'chartType':'', 'title':'', 'axes':[],
           'series':[], 'issues':[], 'metadataStatus':'parsed', 'dataStatus':'unavailable'}
    references = references or {}
    def issue(code, path):
        out['issues'].append({'code':code, 'path':str(path)})
    try:
        if not isinstance(data, bytes) or len(data)>2_000_000:
            raise ValueError('Invalid BIFF chart input')
        records=[]; pos=0
        while pos<len(data):
            sid,size=struct.unpack_from('<HH',data,pos); end=pos+4+size
            if end>len(data): raise ValueError('Truncated BIFF chart record')
            records.append((pos,sid,data[pos+4:end])); pos=end
        if not records or records[0][1]!=0x809 or _u16(records[0][2],2)!=0x20 or records[-1][1]!=0xa:
            raise ValueError('Expected complete BIFF chart substream')
        sources=[]; groups=[]; stack=[]; pending=None; caches={}; cache_id=None
        for offset,sid,raw in records:
            owner=stack[-1] if stack else None
            if sid==0x1003:
                pending={'kind':'series','counts':[_u16(raw,i) for i in (4,6,10)],'refs':{},'name':'','group':None}
                sources.append(pending)
            elif sid==0x1014:
                pending={'kind':'group','type':None}; groups.append(pending)
            elif sid==0x101d:
                pending={'kind':'axis','type':_u16(raw),'label':''};out['axes'].append(pending)
            elif sid==0x1025:
                pending={'kind':'text','text':''}
            elif sid==0x1033:
                stack.append(pending or owner or {'kind':'other'});pending=None
                if len(stack)>100:raise ValueError('BIFF nesting limit')
            elif sid==0x1034:
                if not stack:raise ValueError('Unmatched BIFF End')
                stack.pop();pending=None
            elif sid in TYPES and owner and owner['kind']=='group':owner['type']=TYPES[sid]
            elif sid==0x1051 and owner and owner['kind']=='series':
                ident,rt=raw[:2]
                if ident in owner['refs'] or ident>3 or rt>2:raise ValueError('Invalid BRAI')
                owner['lastRef']=ident
                token_size=_u16(raw,6)
                if len(raw)<8+token_size:raise ValueError('Truncated BRAI formula tokens')
                owner['refs'][ident]={'referenceType':rt,'formulaTokens':raw[8:8+token_size].hex(),**references.get(str(offset),{})}
            elif sid==0x100d and owner:
                value=_string(raw,2,short=True)
                if owner['kind']=='series' and owner.get('lastRef')==0:owner['name']=value
                elif owner['kind']=='text':owner['text']=value
            elif sid==0x1045 and owner and owner['kind']=='series':owner['group']=_u16(raw)
            elif sid==0x104a and owner and owner['kind']=='series':owner['parentSeries']=_u16(raw)
            elif sid==0x105b and owner and owner['kind']=='series':
                if len(raw)!=14 or raw[0] not in (1,2,3,4) or raw[1] not in (1,2,3,4,5) or raw[2] not in (0,1):
                    raise ValueError('Invalid SerAuxErrBar')
                settings={'record':'SerAuxErrBar','sertm':raw[0],'ebsrc':raw[1],'fTeeTop':bool(raw[2])}
                if raw[1]==4:settings['cnum']=_u16(raw,12)
                elif raw[1]!=5:
                    value=struct.unpack_from('<d',raw,4)[0]
                    if not math.isfinite(value):raise ValueError('Invalid error bar value')
                    settings['numValue']=repr(value)
                owner['auxiliary']=settings
            elif sid==0x104b and owner and owner['kind']=='series':
                if len(raw)!=28 or raw[0]>4 or raw[10] not in (0,1) or raw[11] not in (0,1):
                    raise ValueError('Invalid SerAuxTrend')
                intercept=None if _u16(raw,8)==0xffff else struct.unpack_from('<d',raw,2)[0]
                forecast,backcast=struct.unpack_from('<dd',raw,12)
                if any(v is not None and not math.isfinite(v) for v in (intercept,forecast,backcast)):
                    raise ValueError('Invalid trendline setting')
                owner['auxiliary']={'record':'SerAuxTrend','regt':raw[0],'ordUser':raw[1],
                    'numIntercept':intercept,'fEquation':bool(raw[10]),'fRSquared':bool(raw[11]),
                    'numForecast':forecast,'numBackcast':backcast}
            elif sid==0x1027 and owner and owner['kind']=='text':
                link=_u16(raw)
                if link==1:out['title']=owner['text']
                elif link in (2,3,7):
                    out['axes'].append({'objectLink':link,'label':owner['text']})
            elif sid==0x1065:
                cache_id=_u16(raw);caches.setdefault(cache_id,{})
            elif cache_id is not None and sid in (0x203,0x204,0x201,0x205):
                row,col=_u16(raw),_u16(raw,2)
                if row>65535 or col>255:raise ValueError('Invalid cache cell')
                value=None;error=False
                if sid==0x203:
                    number=struct.unpack_from('<d',raw,6)[0]
                    if not math.isfinite(number):raise ValueError('Nonfinite cache number')
                    value=repr(number)
                elif sid==0x204:value=_string(raw,6)
                elif sid==0x205:
                    error=bool(raw[7]);value=('#ERROR:'+str(raw[6])) if error else ('TRUE' if raw[6] else 'FALSE')
                key=(row,col)
                if key in caches[cache_id]:raise ValueError('Duplicate cache cell')
                caches[cache_id][key]={'value':value,'cellState':'error' if error else 'blank' if value is None else 'value',
                                     'sourceCache':{'id':cache_id,'row':row,'column':col}}
        if stack:raise ValueError('Unclosed BIFF structure')
        out['chartType']=','.join(dict.fromkeys(g['type'] for g in groups if g['type']))
        axis_labels={a.get('objectLink'):a.get('label') for a in out['axes'] if a.get('label')}
        out['axes']=[{'id':str(a['type']),'type':'catAx' if a['type']==0 else 'valAx' if a['type']==1 else 'serAx',
                      'label':axis_labels.get({0:3,1:2,2:7}.get(a['type']), '')} for a in out['axes'] if 'type' in a]
        out['auxiliarySeries']=[]
        for idx,source in enumerate(sources):
            if source.get('auxiliary'):
                auxiliary={'seriesIndex':idx,'parentSeries':source.get('parentSeries'),**source['auxiliary']}
                parent=source.get('parentSeries',0)
                if not 1<=parent<=len(sources) or sources[parent-1].get('auxiliary'):
                    issue('invalid_auxiliary_parent',idx)
                else:
                    parent_source=sources[parent-1]
                    parent_names=parent_source['refs'].get(0,{}).get('values') or []
                    auxiliary['parentName']=parent_source['name'] or (parent_names[0] if parent_names else '')
                if auxiliary.get('ebsrc')==4:
                    ref=source['refs'].get(1,{})
                    points=[];count=auxiliary['cnum'];values=ref.get('values')
                    entries={row:cell for (row,col),cell in caches.get(1,{}).items() if col==idx}
                    for row in range(count):
                        cell=entries.get(row)
                        if cell is None and values is not None and len(values)==count:
                            cell={'value':values[row],'cellState':'blank' if values[row] is None else 'value','sourceType':'cellRange'}
                        if cell is None:
                            cell={'value':None,'cellState':'unavailable','status':'unavailable'}
                            issue('missing_error_bar_value',f'{idx}/{row}')
                        elif cell['value'] is not None:
                            try:numeric=Decimal(cell['value']).is_finite()
                            except (InvalidOperation,TypeError):numeric=False
                            if not numeric or cell['cellState']=='error':issue('invalid_error_bar_value',f'{idx}/{row}')
                        points.append({'index':str(row),'status':'parsed',**cell})
                    if len(entries)>count:issue('invalid_error_bar_count',idx)
                    auxiliary['fields']=[{'role':'errorBar','formula':ref.get('formula'),
                        'sourceType':'chartCache' if entries else 'cellRange',
                        'levels':[{'declaredCount':count,'points':points}]}]
                out['auxiliarySeries'].append(auxiliary)
                continue
            group=source['group'];typ=groups[group]['type'] if group is not None and group<len(groups) else None
            if not typ:issue('unresolved_chart_group',idx)
            item={'name':source['name'],'chartType':typ,'axisIds':[], 'fields':[]}
            name_ref=source['refs'].get(0,{})
            if not item['name'] and name_ref.get('values'):item['name']=name_ref['values'][0] or ''
            for ident,role,count in ((2,'yVal' if typ=='Scatter' else 'cat',source['counts'][0]),
                                     (1,'xVal' if typ=='Scatter' else 'val',source['counts'][1]),
                                     (3,'bubbleSize',source['counts'][2])):
                if ident==3 and not count:continue
                ref=source['refs'].get(ident)
                if ref is None:issue('missing_series_reference',f'{idx}/{role}');continue
                points=[];cache=caches.get(ident,{})
                entries={row:cell for (row,col),cell in cache.items() if col==idx}
                source_type='chartCache' if entries else 'cellRange'
                automatic=ref['referenceType']==0 and not ref.get('formula')
                if automatic:source_type='automatic'
                elif entries:
                    if any(row>=count for row in entries):issue('invalid_cache_count',f'{idx}/{role}')
                    fallback=ref.get('values')
                    for row in range(count):
                        if row in entries:
                            cell=entries[row]
                        elif fallback is not None and len(fallback)==count:
                            cell={'value':fallback[row], 'cellState':'blank' if fallback[row] is None else 'value', 'sourceType':'cellRange'}
                        else:
                            cell={'value':None,'cellState':'unavailable','status':'unavailable'}
                            issue('missing_cached_point',f'{idx}/{role}/{row}')
                        points.append({'index':str(row),'status':'parsed',**cell})
                elif ref.get('values') is not None:
                    points=[{'index':str(i),'value':v,'cellState':'blank' if v is None else 'value','status':'parsed'} for i,v in enumerate(ref['values'])]
                else:issue('unresolved_data_reference',f'{idx}/{role}')
                status='parsed' if automatic and count>0 or points and len(points)==count and all(p.get('status')=='parsed' for p in points) else 'unavailable'
                if points and len(points)!=count:issue('inconsistent_dimension_count',f'{idx}/{role}')
                if any(p['cellState']=='error' for p in points):issue('cached_error_value',f'{idx}/{role}');status='partial'
                if role != 'cat':
                    for point in points:
                        if point['value'] is None:continue
                        try:
                            numeric=Decimal(point['value']).is_finite()
                        except (InvalidOperation,TypeError):numeric=False
                        if not numeric:issue('invalid_numeric_dimension',f'{idx}/{role}');status='partial'

                field={'role':role,'sourceType':source_type,'referenceType':ref['referenceType'],'formula':ref.get('formula'),
                       'formulaTokens':ref.get('formulaTokens',''),
                       'status':status,'levels':[{'declaredCount':count,'points':points,'numberFormat':ref.get('numberFormat')}]}
                item['fields'].append(field)
            out['series'].append(item)
        has_values=any(p.get('value') is not None for s in out['series'] for f in s['fields'] if f['role'] in ('val','xVal','yVal','bubbleSize') for l in f['levels'] for p in l['points'])
        out['dataStatus']='partial' if has_values and out['issues'] else 'parsed' if has_values else 'unavailable'
    except (ValueError,IndexError,struct.error,UnicodeError,TypeError) as exc:
        issue('invalid_biff_chart',str(exc));out['dataStatus']='partial' if out['series'] else 'unavailable'
    return out
