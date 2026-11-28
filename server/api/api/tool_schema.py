"""Expose object-union field types without changing the accepted arguments.

Some tool transports inspect only root properties when parsing typed values.
Factor repeated properties into one closed object while keeping branch-specific
required fields, forbidden fields and value constraints equivalent.
"""
from copy import deepcopy


def object_union_schema(schema):
    result=deepcopy(schema)
    if 'properties' in result or not isinstance(result.get('anyOf'),list):
        return result
    if result.get('type','object')!='object':
        return result
    branches=[]
    for branch in result['anyOf']:
        seen=set()
        while isinstance(branch,dict) and '$ref' in branch:
            ref=branch['$ref']
            if not isinstance(ref,str) or not ref.startswith('#/') or ref in seen:
                return result
            # Do not discard sibling validation constraints on a reference.
            if set(branch)-{'$ref','title','description'}:
                return result
            seen.add(ref);branch=result
            for key in ref[2:].split('/'):
                if not isinstance(branch,dict):return result
                branch=branch.get(key.replace('~1','/').replace('~0','~'))
        if (not isinstance(branch,dict) or branch.get('type')!='object'
                or branch.get('additionalProperties') is not False
                or 'patternProperties' in branch or not isinstance(branch.get('properties'),dict)):
            return result
        branches.append(branch)
    if not branches:return result
    variants={}
    for branch in branches:
        for name,prop in branch['properties'].items():
            values=variants.setdefault(name,[])
            if prop not in values:values.append(prop)
    # Hoist common field schemas once. Branches keep only distinguishing rules.
    allowed={'type','properties','required','additionalProperties','title','description'}
    if any(set(branch)-allowed for branch in branches):
        result.update(type='object',properties={name:deepcopy(values[0]) if len(values)==1 else {'anyOf':deepcopy(values)} for name,values in variants.items()})
        return result
    properties={name:deepcopy(values[0]) if len(values)==1 else {'anyOf':deepcopy(values)} for name,values in variants.items()}
    guards=[]
    for branch in branches:
        guard={}
        if branch.get('required'):guard['required']=deepcopy(branch['required'])
        forbidden=sorted(set(properties)-set(branch['properties']))
        if forbidden:guard['not']={'anyOf':[{'required':[name]} for name in forbidden]}
        different={name:deepcopy(prop) for name,prop in branch['properties'].items()
                   if len(variants[name])>1}
        if different:guard['properties']=different
        guards.append(guard)
    result.update(type='object',additionalProperties=False,properties=properties,anyOf=guards)
    def referenced(value):
        if isinstance(value,list):return any(referenced(v) for v in value)
        return isinstance(value,dict) and ('$ref' in value or any(referenced(v) for v in value.values()))
    if not referenced({k:v for k,v in result.items() if k!='$defs'}):result.pop('$defs',None)
    return result
