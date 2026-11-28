"""Equivalent schema projection; never coerce model-produced arguments."""
from copy import deepcopy
import itertools

import jsonschema
import pytest
from pydantic import BaseModel, ConfigDict, TypeAdapter

from api.document_contracts import TextLookupArguments, ChunkSearchArguments
from api.tool_schema import object_union_schema


def accepted(schema,value):
    return jsonschema.Draft202012Validator(schema).is_valid(value)


@pytest.mark.parametrize('table_reader',[False,True])
def test_search_projection_keeps_branch_rules_and_exposes_root_types(table_reader):
    model=TextLookupArguments|ChunkSearchArguments
    if table_reader:
        class BaseTableRead(BaseModel):
            model_config = ConfigDict(extra='forbid')
            content_id: int
            table_id: str
        model=model|BaseTableRead
    original=TypeAdapter(model).json_schema();before=deepcopy(original)
    projected=object_union_schema(original)
    jsonschema.Draft202012Validator.check_schema(projected)
    assert original==before
    assert len(__import__('json').dumps(projected))<len(__import__('json').dumps(original))
    assert projected['properties']['keywords']['type']=='array'
    assert projected['properties']['limit']['type']=='integer'
    assert object_union_schema(projected)==projected
    values=[{}, {'query':'안내'}, {'query':'안내','extra':'unknown'},
        {'content_id':7,'table_id':'table1'}, {'query':'안내','content_id':7,'table_id':'table1'},
        {'content_id':7,'table_id':'table1','row_end':0}]
    for keywords,cid,limit in itertools.product([[],['안내'],'["안내"]',None],[None,7,0,'7'],[5,'5',0]):
        value={'query':'안내','keywords':keywords,'limit':limit}
        if cid is not None:value['content_id']=cid
        values.append(value)
    assert all(accepted(original,v)==accepted(projected,v) for v in values)
    assert not accepted(projected,{'query':'안내','keywords':'["안내"]'})


def test_different_field_types_remain_a_union_and_branch_exclusivity_is_preserved():
    schema={'anyOf':[
        {'type':'object','properties':{'kind':{'const':'a'},'value':{'type':'array','items':{'type':'integer'}}},
         'required':['kind','value'],'additionalProperties':False},
        {'type':'object','properties':{'kind':{'const':'b'},'value':{'type':'string'}},
         'required':['kind','value'],'additionalProperties':False}]}
    result=object_union_schema(schema)
    assert result['properties']['value']['anyOf']==[{'type':'array','items':{'type':'integer'}},{'type':'string'}]
    for kind,value in itertools.product(['a','b'],[[1],'[1]',1,None]):
        assert accepted(schema,{'kind':kind,'value':value})==accepted(result,{'kind':kind,'value':value})


@pytest.mark.parametrize('schema',[
 {'type':'object','properties':{'x':{'type':'array'}},'additionalProperties':False},
 {'anyOf':[{'type':'string'},{'type':'integer'}]},
 {'anyOf':[{'type':'object','properties':{'x':{'type':'array'}}}]},
 {'anyOf':[{'$ref':'https://example.test/schema'}]},
 {'$defs':{'Loop':{'$ref':'#/$defs/Loop'}},'anyOf':[{'$ref':'#/$defs/Loop'}]},
 {'anyOf':[{'$ref':'#/$defs/Missing'}]},
])
def test_unsupported_or_already_flat_schemas_are_left_unchanged(schema):
    assert object_union_schema(schema)==schema
