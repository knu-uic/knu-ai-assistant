import pytest
from common_tools.execution_state import execution_state,validate_execution_state

@pytest.mark.parametrize('unit',['page','row','record'])
def test_provider_neutral_state_has_no_payload_field_inference(unit):
 state=execution_state(scope='opaque',unit=unit,completion_required=True,
  requested=['a','b'],completed=['a'],pending=['b'],
  continuations=[{'units':['b'],'arguments':{'cursor':'opaque-token'}}],sources=[{'ref':'local:file:a'}])
 assert state['pending']==['b'] and validate_execution_state(state)==state


def test_inconsistent_progress_is_rejected():
 with pytest.raises(ValueError):execution_state(scope='opaque',unit='record',requested=[1],completed=[1],pending=[1])


def test_school_adapter_produces_only_schema_valid_continuations():
 from api.document_contracts import CurriculumLookupArguments, DOCUMENT_TOOL_ARGUMENTS
 from adapters.knu_execution_state import curriculum_execution_state
 args=CurriculumLookupArguments(departments=['컴퓨터공학과'],admission_years=list(range(2014,2027)))
 result={'requested_years':list(range(2014,2027)),'found_years':list(range(2014,2021)),
  'missing_years':[],'pending_years':list(range(2021,2027)),
  'next_queries':[{'admission_year':y,'offset':0} for y in range(2021,2027)],'pages':[]}
 progress=curriculum_execution_state(result,args,'컴퓨터공학과')
 payload=DOCUMENT_TOOL_ARGUMENTS['knu_documents_lookup'].validate_python(progress['continuations'][0]['arguments'])
 assert payload.scope.admission_years==list(range(2021,2027))
 assert progress['completed']==list(range(2014,2021))
