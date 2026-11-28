"""Explicit, provider-neutral progress metadata; source adapters own its meaning."""
from copy import deepcopy


def execution_state(*, scope, unit, completion_required=False, requested=(), completed=(),
                    unavailable=(), pending=(), continuations=(), sources=()):
    value={'version':1,'scope':scope,'unit':unit,'completion_required':completion_required,
           'requested':list(requested),'completed':list(completed),'unavailable':list(unavailable),
           'pending':list(pending),'continuations':list(continuations),'sources':list(sources)}
    return validate_execution_state(value)


def validate_execution_state(value):
    if not isinstance(value,dict) or type(value.get('version')) is not int or value.get('version')!=1:
        raise ValueError('Unsupported execution-state contract')
    if not all(isinstance(value.get(k),str) and value[k] for k in ('scope','unit')):
        raise ValueError('Execution state requires opaque scope and unit identifiers')
    if type(value.get('completion_required')) is not bool:
        raise ValueError('Execution state requires an explicit completion policy')
    groups={}
    for key in ('requested','completed','unavailable','pending'):
        items=value.get(key)
        if not isinstance(items,list) or any(type(x) not in (str,int) for x in items):
            raise ValueError('Invalid execution-state units')
        groups[key]=set(items)
        if len(groups[key])!=len(items):raise ValueError('Duplicate execution-state units')
    done,missing,pending=(groups[k] for k in ('completed','unavailable','pending'))
    if done&missing or done&pending or missing&pending or done|missing|pending!=groups['requested']:
        raise ValueError('Execution-state coverage must be a complete, disjoint partition')
    if not isinstance(value.get('continuations'),list) or any(not isinstance(c,dict) or not isinstance(c.get('arguments'),dict) for c in value['continuations']):
        raise ValueError('Invalid continuation arguments')
    if not isinstance(value.get('sources'),list) or any(not isinstance(s,dict) or not isinstance(s.get('ref'),str) for s in value['sources']):
        raise ValueError('Invalid source references')
    return deepcopy(value)
