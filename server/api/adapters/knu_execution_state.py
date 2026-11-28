"""Translate school lookup semantics to the common execution-state contract."""
from collections import defaultdict
import hashlib,json
from common_tools.execution_state import execution_state


def curriculum_execution_state(result,args,department,*,query=None,keywords=()):
    requested=list(dict.fromkeys(result.get('requested_years',[])))
    if not requested:return None
    missing=list(dict.fromkeys(result.get('missing_years',[])))
    completed=[v for v in result.get('found_years',[]) if v not in result.get('pending_years',[])]
    pending=[v for v in requested if v not in completed and v not in missing]
    groups=defaultdict(list)
    for cursor in result.get('next_queries',[]):
        if cursor['admission_year'] in pending:groups[cursor['offset']].append(cursor['admission_year'])
    scope={'type':'curriculum','departments':[department],'admission_type':args.admission_type}
    if args.representation != 'source':
        scope['table_format']='labels' if args.representation == 'search' else args.representation
    base={'limit':args.limit,'max_chars':args.max_chars}
    if query is not None:
        base['query']=query
        if keywords:
            base['keywords']=list(keywords)
    continuations=[{'units':[y for y in requested if y in years],
        'arguments':{**base,'scope':{**scope,'admission_years':[y for y in requested if y in years]},'offset':offset}}
        for offset,years in groups.items()]
    sources={}
    for page in result.get('pages',[]):
        ref=page.get('document_ref') or f"knu:document:{page['content_id']}"
        sources[ref]={'ref':ref,'revision':page.get('source_sha256'),
            'range':{'start':1,'end':1},'location':{'page':page.get('page_number')},
            'attributes':{'label':page.get('year_label'),'applies_from':page.get('admission_year_start'),
                          'applies_through':page.get('admission_year_end')},
            'tables':[{k:t[k] for k in ('table_id','row_count','column_count') if k in t} for t in page.get('tables',[])]}
    scope_id=hashlib.sha256(json.dumps([department,args.admission_type,query,list(keywords)],ensure_ascii=False).encode()).hexdigest()
    return execution_state(scope=scope_id,unit='admission_year',completion_required=query is None,
        requested=requested,completed=completed,unavailable=missing,pending=pending,
        continuations=continuations,sources=list(sources.values()))
