import pytest
from pydantic import ValidationError
from notice_metadata import NormalizedAudience, empty_audience, legacy_audience, audience_rows
from schema import RefinementSchema
from api.editorial import NoticeMetadataEdit


def test_schema_constrains_grade_type_and_values():
    schema=RefinementSchema.model_json_schema()
    fields=schema['$defs']['NormalizedAudience']['properties']
    assert fields['grades']['type']=='array'
    assert fields['grades']['items']=={'enum':[1,2,3,4],'type':'integer'}
    assert set(schema['$defs']['NormalizedAudience']['required'])==set(fields)
    assert schema['additionalProperties'] is False
    assert 'audiences' not in schema['properties']


@pytest.mark.parametrize('grades', ['3学년', '3', '3~4학년', ['3'], ['3학년'], [True], [3.0], [0], [5]])
def test_llm_and_editor_reject_noncanonical_grades(grades):
    audience={**empty_audience(),'grade_scope':'specified','grades':grades}
    with pytest.raises(ValidationError):
        RefinementSchema(summary='요약',category='수강',audience=audience)
    with pytest.raises(ValidationError):
        NoticeMetadataEdit(audience=audience)


@pytest.mark.parametrize('scope,grades', [('specified',[]),('all',[3]),('unspecified',[3])])
def test_scope_and_values_cannot_contradict(scope,grades):
    with pytest.raises(ValidationError):
        NormalizedAudience(**{**empty_audience(),'grade_scope':scope,'grades':grades})


def test_grades_are_sorted_and_deduplicated_and_used_by_existing_sql():
    value=NormalizedAudience(**{**empty_audience(),'grade_scope':'specified','grades':[4,3,3]})
    assert value.grades==[3,4]
    assert [v['value'] for v in audience_rows(value)]==['3학년','4학년']


@pytest.mark.parametrize('text,expected', [('3학년',[3]),('3',[3]),('3~4학년',[3,4]),('3학년~4학년',[3,4]),('1,3학년',[1,3])])
def test_legacy_adapter_is_separate_from_llm_schema(text,expected):
    value=legacy_audience([{'kind':'grade','value':text,'source_text':text}])
    assert value.grade_scope=='specified' and value.grades==expected


def test_unknown_and_compound_legacy_conditions_are_not_guessed():
    value=legacy_audience([{'kind':'grade','value':'컴공 3학년 또는 경영 4학년'},
                          {'kind':'department','value':'공과대학'}])
    assert value.grade_scope==value.department_scope=='all'
    assert 'unresolved' not in value.model_dump() and audience_rows(value)==[]
    assert legacy_audience([]).grade_scope=='all'
    assert legacy_audience([{'kind':'grade','value':'전 학년'}]).grade_scope=='all'


def test_department_and_status_codes_are_closed_sets():
    with pytest.raises(ValidationError):
        NormalizedAudience(**{**empty_audience(),'department_scope':'specified','department_codes':['컴공']})
    with pytest.raises(ValidationError):
        NormalizedAudience(**{**empty_audience(),'enrollment_scope':'specified','enrollment_statuses':['재학생']})
    value=legacy_audience([{'kind':'department','value':'소프트웨어학과'},{'kind':'enrollment_status','value':'재학생'}])
    assert value.department_codes==['software'] and value.enrollment_statuses==['enrolled']
    assert '소프트웨어학과' in [r['value'] for r in audience_rows(value)]


def test_llm_cannot_use_old_free_text_audiences():
    with pytest.raises(ValidationError):
        RefinementSchema(summary='요약',category='수강',audiences=[{'kind':'grade','value':'3~4학년'}])


@pytest.mark.parametrize('period', [
    {'kind':'application','starts_on':'2026.10.23','source_text':'10월 23일'},
    {'kind':'application','starts_on':'2026-02-30','source_text':'2월 30일'},
    {'kind':'application','starts_on':'2026-10-23','ends_on':'2026-10-01','source_text':'기간'},
])
def test_llm_periods_are_iso_calendar_dates_with_valid_order(period):
    with pytest.raises(ValidationError):
        RefinementSchema(summary='요약',category='수강',audience=empty_audience(),periods=[period])


def test_strict_provider_schema_contains_no_open_ended_objects():
    from openai.lib._pydantic import to_strict_json_schema
    schema=to_strict_json_schema(RefinementSchema)
    def check(value):
        if isinstance(value,dict):
            if value.get('type')=='object':
                assert value['additionalProperties'] is False
                assert set(value['required'])==set(value['properties'])
            for child in value.values():check(child)
        elif isinstance(value,list):
            for child in value:check(child)
    check(schema)



def test_storage_boundary_rejects_invalid_canonical_grades_before_writing(monkeypatch):
    from contextlib import contextmanager
    from db import documents

    class Connection:
        result = None

        def execute(self, sql, _params):
            if "SELECT n.content_id" in sql:
                self.result = None
            elif "SELECT department,name,kind" in sql:
                self.result = ("공통", "학교 공지", "notice")
            else:
                pytest.fail("Invalid audience must not reach a write")
            return self

        def fetchone(self):
            return self.result

    @contextmanager
    def connection():
        yield Connection()

    monkeypatch.setattr(documents.sync_pool, "connection", connection)
    with pytest.raises(ValidationError):
        documents.insert_document(1, "https://test", "공지", "원문", "수강",
            audience={**empty_audience(), "grade_scope":"specified", "grades":["3학년"]})


def test_free_text_qualifications_are_not_classification_fields():
    value=empty_audience()
    assert 'eligibility' not in value and 'unresolved' not in value
    for key in ('eligibility','unresolved'):
        with pytest.raises(ValidationError):
            RefinementSchema(summary='요약',category='장학',audience={**value,key:['평점 3.0 이상']})
    assert audience_rows(legacy_audience([{'kind':'eligibility','value':'평점 3.0 이상'}]))==[]


def test_old_canonical_records_exclude_free_text_without_mutating_original():
    from notice_metadata import stored_audience
    old={**empty_audience(),'grade_scope':'specified','grades':[3],
         'department_scope':'unresolved','eligibility':['평점 3.0 이상'],'unresolved':['공과대학'],
         'evidence':[{'field':'eligibility','source_text':'평점 3.0 이상'}]}
    new=stored_audience(old)
    assert new.grades==[3] and new.department_scope=='all'
    assert 'eligibility' not in new.model_dump() and new.evidence==[]
    assert old['eligibility']==['평점 3.0 이상']


def test_unresolved_is_a_processing_status_and_cannot_have_category_values():
    with pytest.raises(ValidationError):
        NormalizedAudience(**{**empty_audience(),'grade_scope':'unresolved','grades':[3]})
    from notice_metadata import stored_audience
    assert audience_rows(stored_audience({**empty_audience(),'grade_scope':'unresolved'}))==[]



def test_student_level_is_independent_of_enrollment_and_has_no_region_field():
    value=NormalizedAudience(**{**empty_audience(),'student_level_scope':'specified','student_levels':['graduate','undergraduate']})
    assert value.student_levels==['graduate','undergraduate']
    assert value.enrollment_scope=='all' and value.enrollment_statuses==[]
    assert {r['value'] for r in audience_rows(value)}=={'학부생','대학원생'}
    assert all(r['kind']=='student_level' for r in audience_rows(value))
    assert all('region' not in name for name in NormalizedAudience.model_fields)
    edited=NoticeMetadataEdit(audience=value)
    assert edited.audience.enrollment_statuses==[]


def test_undergraduate_on_leave_has_two_independent_dimensions():
    value=NormalizedAudience(**{**empty_audience(),'student_level_scope':'specified','student_levels':['undergraduate'],
                               'enrollment_scope':'specified','enrollment_statuses':['on_leave']})
    assert {(r['kind'],r['value']) for r in audience_rows(value)}=={('student_level','학부생'),('enrollment_status','휴학생')}


@pytest.mark.parametrize('scope,levels', [('specified',[]),('all',['undergraduate']),('specified',['학부생']),('specified',['enrolled']),('specified',['phd'])])
def test_invalid_student_level_values_are_rejected_by_llm_and_admin(scope,levels):
    value={**empty_audience(),'student_level_scope':scope,'student_levels':levels}
    with pytest.raises(ValidationError): RefinementSchema(summary='요약',category='수강',audience=value)
    with pytest.raises(ValidationError): NoticeMetadataEdit(audience=value)


def test_old_data_does_not_infer_education_stage_from_student_status_or_evidence():
    from notice_metadata import stored_audience
    old=empty_audience();old.pop('student_level_scope');old.pop('student_levels')
    old['evidence']=[{'field':'grades','source_text':'학부생 및 대학원생'}]
    value=stored_audience(old)
    assert value.student_level_scope=='all' and value.student_levels==[]
    old_rows=legacy_audience([{'kind':'enrollment_status','value':'재학생'}])
    assert old_rows.student_levels==[]


def test_model_schema_has_no_confidence_and_rejects_scores():
    import json
    schema=RefinementSchema.model_json_schema()
    assert 'confidence' not in json.dumps(schema)
    scored={**empty_audience(),'evidence':[{'field':'grades','source_text':'3학년','confidence':1.0}]}
    with pytest.raises(ValidationError): RefinementSchema(summary='요약',category='수강',audience=scored)
    with pytest.raises(ValidationError):
        RefinementSchema(summary='요약',category='수강',audience=empty_audience(),periods=[{'kind':'event','starts_on':'2026-10-23','source_text':'행사일','confidence':1.0}])


def test_historical_scores_are_discarded_at_admin_and_storage_boundaries():
    from notice_metadata import stored_audience
    scored={**empty_audience(),'student_level_scope':'specified','student_levels':['undergraduate','graduate'],
            'evidence':[{'field':'student_levels','source_text':'학부생 및 대학원생','confidence':1.0}]}
    canonical=stored_audience(scored)
    assert 'confidence' not in str(canonical.model_dump())
    assert 'confidence' not in str(audience_rows(canonical))
    edit=NoticeMetadataEdit(audience=scored,periods=[{'kind':'event','starts_on':'2026-10-23','confidence':1.0}])
    assert 'confidence' not in str(edit.model_dump())


def test_application_details_are_not_part_of_llm_or_editor_contract():
    assert 'application' not in RefinementSchema.model_json_schema()['properties']
    with pytest.raises(ValidationError):
        RefinementSchema(summary='요약',category='수강',audience=empty_audience(),application={'method':'온라인 접수'})
    edit=NoticeMetadataEdit(periods=[{'kind':'application','starts_on':'2026-10-23'}],application={'method':'과거 편집 요청'})
    assert 'application' not in edit.model_dump()
    assert edit.periods[0].kind=='application'


def test_new_scope_schema_matches_sql_all_or_specified_only():
    schema=RefinementSchema.model_json_schema()['$defs']['NormalizedAudience']['properties']
    for key in ('grade_scope','department_scope','student_level_scope','enrollment_scope'):
        assert schema[key]['enum']==['all','specified']
        assert empty_audience()[key]=='all'


def test_source_board_assigns_department_and_cannot_be_broadened_by_model():
    from notice_metadata import with_source_department
    value=with_source_department(empty_audience(),'경영학과','경영학과 학과공지')
    assert value.department_scope=='specified' and value.department_codes==['business']
    assert value.grade_scope==value.enrollment_scope==value.student_level_scope=='all'
    assert audience_rows(value)==[{'kind':'department','value':'경영학과','source_text':'수집 게시판 기준: 경영학과 학과공지'}]
    wrong_model={**empty_audience(),'department_scope':'specified','department_codes':['computer']}
    assert with_source_department(wrong_model,'경영학과').department_codes==['business']
    assert with_source_department(empty_audience(),'공통').department_scope=='all'
