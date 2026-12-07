from schema import (
    MetadataSchema,
    NoticeAudienceSchema,
    NoticePeriodSchema,
    RefinementSchema,
)
import pipelines.refine as refine_module
import model as model_module
from langchain_core.messages import HumanMessage, SystemMessage
import pytest
from model import _local_extra_body
from notice_metadata import empty_audience
import json


class _FakeStructuredModel:
    def batch(self, _prompts, **_kwargs):
        return [
            RefinementSchema(
                summary="핵심 요약",
                category="취업(진로)",
                periods=[
                    NoticePeriodSchema(
                        kind="application",
                        starts_on="2026-07-20",
                        ends_on="2026-08-04",
                        source_text="2026. 7. 20.부터 8. 4.까지 신청",

                    )
                ],
                audience={**empty_audience(), 'enrollment_scope':'specified', 'enrollment_statuses':['enrolled'],
                    'evidence':[{'field':'enrollment_statuses','source_text':'재학생 대상'}]},
            )
        ]


class _FakeLlm:
    def __init__(self):
        self.schema = None
        self.kwargs = None

    def with_structured_output(self, schema, **kwargs):
        self.schema = schema
        self.kwargs = kwargs
        return _FakeStructuredModel()


def test_local_refine_extracts_metadata_without_regenerating_original(monkeypatch):
    fake_llm = _FakeLlm()
    monkeypatch.setattr(refine_module, "get_refine_llm", lambda: fake_llm)
    monkeypatch.setattr(refine_module, "VLM_PROVIDER", "local")

    original_content = "원문은 모델 출력이 아니라 crawler 결과를 그대로 보존해야 한다."
    refined = refine_module.refine(
        [
            {
                "title": "WEST 모집",
                "url": "https://example.test/west",
                "date": "2026-07-29",
                "content": original_content,
                "body_content": original_content,
                "assets": [],
                "extra": {"source": "test"},
            }
        ]
    )

    assert fake_llm.schema is RefinementSchema
    assert fake_llm.kwargs == {"method": "json_schema"}
    assert len(refined) == 1

    document, assets, extra = refined[0]
    assert isinstance(document, MetadataSchema)
    assert document.title == "WEST 모집"
    assert document.content == original_content
    assert document.url == "https://example.test/west"
    assert document.summary == "핵심 요약"
    assert document.start_date == "2026-07-20"
    assert document.end_date == "2026-08-04"
    assert document.target == ["재학생"]
    assert "topics" not in type(document).model_fields
    assert "series_key" not in type(document).model_fields
    assert "extraction_confidence" not in type(document).model_fields
    assert document.periods[0].source_text == "2026. 7. 20.부터 8. 4.까지 신청"
    assert "application" not in type(document).model_fields
    assert assets == []
    assert extra == {"source": "test"}


def test_ollama_refine_uses_native_json_schema(monkeypatch):
    monkeypatch.setattr(
        refine_module,
        "load_settings",
        lambda: {"refine": {"provider": "ollama"}},
    )

    assert refine_module._structured_output_kwargs() == {"method": "json_schema"}


def test_refinement_json_schema_bounds_local_model_output():
    schema = RefinementSchema.model_json_schema()
    properties = schema["properties"]

    assert properties["summary"]["maxLength"] == 700
    assert "topics" not in properties
    assert "series_key" not in properties
    assert "extraction_confidence" not in properties
    assert properties["periods"]["maxItems"] == 1
    assert 'audiences' not in properties
    assert 'audience' in schema['required']
    audience=schema['$defs']['NormalizedAudience']
    assert audience['properties']['grades']['items']=={'enum':[1,2,3,4],'type':'integer'}
    assert audience['additionalProperties'] is False

    assert set(properties)=={'summary','category','periods','audience'}


def test_refinement_and_editor_reject_multiple_schedules():
    from api.editorial import NoticeMetadataEdit
    from pydantic import ValidationError

    schedules = [
        {"kind": "application", "ends_on": "2026-11-30", "source_text": "11월 30일까지 신청"},
        {"kind": "result_announcement", "starts_on": "2026-12-15", "source_text": "12월 15일 발표"},
    ]
    with pytest.raises(ValidationError):
        RefinementSchema(summary="공모 안내", category="행사(공모전)", periods=schedules, audience=empty_audience())
    with pytest.raises(ValidationError):
        NoticeMetadataEdit(periods=schedules)


def test_refine_provider_is_independent_from_image_provider(monkeypatch):
    monkeypatch.setattr(refine_module, "VLM_PROVIDER", "google")
    monkeypatch.setattr(
        refine_module,
        "load_settings",
        lambda: {"vlm": {"provider": "google"}, "refine": {"provider": "lmstudio"}},
    )

    assert refine_module._structured_output_kwargs() == {"method": "json_schema"}


def test_refine_llm_selects_refine_settings_not_image_settings(monkeypatch):
    refine_settings = {"provider": "ollama", "model": "notice-model", "base_url": "", "api_key": ""}
    monkeypatch.setattr(
        model_module,
        "load_settings",
        lambda: {"vlm": {"provider": "google", "model": "image-model"}, "refine": refine_settings},
    )
    monkeypatch.setattr(model_module, "_text_llm", lambda settings: settings)
    assert model_module.get_refine_llm() is refine_settings


def test_codex_refine_uses_login_provider_and_validates_json(monkeypatch):
    monkeypatch.setattr(
        model_module,
        "load_settings",
        lambda: {"refine": {"provider": "openai-codex", "model": "codex-model", "reasoning_effort": "low"}},
    )
    calls = []
    def fake_codex_response(prompt, *, model, instructions, output_schema, reasoning_effort, prefer_reasoning_off):
        assert output_schema["$defs"]["NormalizedAudience"]["properties"]["grades"]["items"]["type"] == "integer"
        assert reasoning_effort == "low"
        assert prefer_reasoning_off
        calls.append((prompt, model, instructions))
        return json.dumps({'summary':'신청 안내','category':'수강','audience':empty_audience()})
    monkeypatch.setattr(model_module, "codex_response", fake_codex_response)

    client = model_module.get_refine_llm().with_structured_output(RefinementSchema)
    result = client.invoke([SystemMessage(content="근거만 사용"), HumanMessage(content="공지")])
    assert result.summary == "신청 안내"
    assert result.category == "수강"
    assert calls[0][1] == "codex-model"
    assert calls[0][0] == "공지"
    assert "근거만 사용" in calls[0][2]
    assert "JSON" in calls[0][2]

    monkeypatch.setattr(model_module, "codex_response", lambda *_args, **_kwargs: "not JSON")
    with pytest.raises(model_module.RefineOutputError):
        client.invoke([HumanMessage(content="공지")])


def test_local_provider_uses_native_thinking_switch():
    assert _local_extra_body("ollama") == {"reasoning_effort": "none"}
    assert _local_extra_body("lmstudio") == {"reasoning_effort": "none"}



def test_openai_refine_requests_strict_json_schema(monkeypatch):
    monkeypatch.setattr(refine_module,'load_settings',lambda:{'refine':{'provider':'openai'}})
    assert refine_module._structured_output_kwargs()=={'method':'json_schema','strict':True}


def test_invalid_model_grades_are_retried_and_never_silently_coerced(monkeypatch):
    class Model:
        def batch(self,*args,**kwargs):
            return [{'summary':'요약','category':'수강','audience':{**empty_audience(),'grade_scope':'specified','grades':['3학년']}}]
        def invoke(self,messages):
            return {'summary':'요약','category':'수강','audience':{**empty_audience(),'grade_scope':'specified','grades':[3,4]}}
    class Llm:
        def with_structured_output(self,*args,**kwargs):return Model()
    monkeypatch.setattr(refine_module,'get_refine_llm',lambda:Llm())
    result=refine_module.refine([{'title':'3~4학년 모집','url':'https://test/grade','content':'3~4학년 대상'}])[0][0]
    assert result.audience.grades==[3,4]
    assert [a.value for a in result.audiences]==['3학년','4학년']


def test_repeated_invalid_output_keeps_item_out_of_saved_results(monkeypatch):
    from langchain_core.exceptions import OutputParserException
    class Model:
        calls=0
        def invoke(self,messages):
            self.calls+=1
            raise OutputParserException('invalid grade string')
    model=Model()
    monkeypatch.setattr(refine_module.time,'sleep',lambda _:None)
    assert refine_module._invoke_with_retry(model,SystemMessage(content=''),{'title':'공지','url':'https://test','content':'본문'}) is None
    assert model.calls==refine_module._MAX_ATTEMPTS


def test_undated_application_is_omitted_and_retry_names_the_period_error(monkeypatch):
    payload = {'summary': 'TA 장학생 모집', 'category': '장학', 'audience': empty_audience()}
    notice = {'title': 'TA 장학생 모집', 'url': 'https://test/ta', 'content': '신청서를 이메일로 제출'}
    invalid = {**payload, 'periods': [{'kind': 'application', 'source_text': notice['content']}]}
    correction_prompts = []
    retry_responses = iter([invalid, {**payload, 'periods': []}])

    class Model:
        def with_structured_output(self, *args, **kwargs):
            return self

        def batch(self, prompts, **kwargs):
            assert '신청 방법만 있고 시작일과 마감일이 모두 없으면 신청 일정은 생략한다' in prompts[0][1].content
            return [invalid]

        def invoke(self, messages):
            correction_prompts.append(messages[1].content)
            return next(retry_responses)

    monkeypatch.setattr(refine_module, 'get_refine_llm', Model)
    monkeypatch.setattr(refine_module.time, 'sleep', lambda _: None)

    result = refine_module.refine([notice])[0][0]
    assert result.category == '장학'
    assert result.periods == []
    assert result.content == notice['content']
    assert len(correction_prompts) == 2
    assert 'periods.0' in correction_prompts[1]
    assert '원문에 두 날짜가 모두 없으면 해당 일정을 생략하세요' in correction_prompts[1]



def test_year_adjustment_does_not_invert_cross_year_period():
    from notice_metadata import NormalizedAudience
    result=MetadataSchema(title='모집',content='12월 20일~1월 10일',url='https://test',summary='요약',category='수강',
        audience=NormalizedAudience(**empty_audience()),periods=[{'kind':'application','starts_on':'2026-12-20','ends_on':'2027-01-10','source_text':'12월 20일~1월 10일'}])
    refine_module._adjust_result_dates(result,{'title':'모집','date':'2026-12-01','content':'12월 20일~1월 10일'})
    assert result.periods[0].starts_on=='2026-12-20' and result.periods[0].ends_on=='2027-01-10'



def test_youth_ai_notice_extracts_student_levels_without_inventing_enrollment(monkeypatch):
    source='충남 지역 대학 학부생 및 대학원생'
    class Model:
        def batch(self,*args,**kwargs):
            return [{'summary':'AI 기초교육','category':'행사(공모전)','audience':{**empty_audience(),
                'student_level_scope':'specified','student_levels':['undergraduate','graduate'],
                'evidence':[{'field':'student_levels','source_text':source}]}}]
    class Llm:
        def with_structured_output(self,schema,**kwargs):
            assert schema.model_json_schema()['$defs']['NormalizedAudience']['properties']['student_levels']['items']['enum']==['undergraduate','graduate']
            return Model()
    monkeypatch.setattr(refine_module,'get_refine_llm',lambda:Llm())
    result=refine_module.refine([{'title':'안내 - 청년대상 AI 기초교육','url':'https://test/youth-ai','content':source}])[0][0]
    assert set(result.audience.student_levels)=={'undergraduate','graduate'}
    assert result.audience.enrollment_scope=='all' and result.audience.enrollment_statuses==[]
    assert set(result.target)=={'학부생','대학원생'}
    assert all(a.kind=='student_level' for a in result.audiences)


def test_refine_prompt_forbids_confidence_calculation():
    assert '신뢰도·확률·confidence 점수는 계산하거나 출력하지 않는다' in refine_module.SYSTEM_PROMPT
