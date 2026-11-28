"""Canonical notice audiences shared by extraction, storage and admin edits.

Department codes are application identifiers for configured crawlers, not official
university codes. Unknown departments/compound qualifications remain unresolved.
"""
import re
from typing import Literal
from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator

Scope = Literal['all', 'specified']
DepartmentCode = Literal['computer', 'software', 'business']
StudentLevel = Literal['undergraduate', 'graduate']
EnrollmentStatus = Literal['enrolled', 'on_leave', 'completed', 'graduated']
Grade = Literal[1, 2, 3, 4]
DEPARTMENTS = {'computer':'컴퓨터공학과', 'software':'소프트웨어공학과', 'business':'경영학과'}
DEPARTMENT_ALIASES = {'컴퓨터공학과':'computer', '컴공':'computer', '소프트웨어공학과':'software',
    '소프트웨어학과':'software', '경영학과':'business'}
STUDENT_LEVEL_LABELS = {'undergraduate':'학부생', 'graduate':'대학원생'}
ENROLLMENT_LABELS = {'enrolled':'재학생', 'on_leave':'휴학생', 'completed':'수료생', 'graduated':'졸업생'}


def canonical_department_name(name: str | None) -> str | None:
    return DEPARTMENTS.get(DEPARTMENT_ALIASES.get(name), name)


def department_match_names(names: list[str]) -> list[str]:
    """Match both software department names stored by the school and earlier crawls."""
    options = [canonical_department_name(name) for name in names]
    if DEPARTMENTS['software'] in options:
        options.extend(alias for alias, code in DEPARTMENT_ALIASES.items() if code == 'software')
    return list(dict.fromkeys(options))


class AudienceEvidence(BaseModel):
    model_config = ConfigDict(extra='forbid')
    field: Literal['grades', 'departments', 'enrollment_statuses', 'student_levels']
    source_text: str = Field(max_length=800)


class NormalizedAudience(BaseModel):
    model_config = ConfigDict(extra='forbid')
    grade_scope: Scope
    grades: list[Grade] = Field(max_length=4)
    department_scope: Scope
    department_codes: list[DepartmentCode] = Field(max_length=3)
    student_level_scope: Scope
    student_levels: list[StudentLevel] = Field(max_length=2)
    enrollment_scope: Scope
    enrollment_statuses: list[EnrollmentStatus] = Field(max_length=4)
    evidence: list[AudienceEvidence] = Field(max_length=40)

    @field_validator('grades', mode='before')
    @classmethod
    def integers_only(cls, value):
        if not isinstance(value, list) or any(type(item) is not int for item in value):
            raise ValueError('grades는 1~4의 정수 배열이어야 합니다. 문자열·불리언은 허용하지 않습니다.')
        return value

    @model_validator(mode='after')
    def consistent(self):
        for scope_name, values_name in [('grade_scope','grades'),('department_scope','department_codes'),('enrollment_scope','enrollment_statuses'),('student_level_scope','student_levels')]:
            scope, values = getattr(self,scope_name), getattr(self,values_name)
            if scope == 'specified' and not values:
                raise ValueError(f'{scope_name}=specified이면 {values_name}이 필요합니다.')
            if scope == 'all' and values:
                raise ValueError(f'{scope_name}={scope}이면 {values_name}은 빈 배열이어야 합니다.')
            setattr(self,values_name,sorted(set(values)))
        return self


def empty_audience():
    return {'grade_scope':'all','grades':[], 'department_scope':'all','department_codes':[],
            'student_level_scope':'all','student_levels':[], 'enrollment_scope':'all','enrollment_statuses':[], 'evidence':[]}


def legacy_audience(items):
    """Conservative adapter for existing stored/editor data; never called on LLM output."""
    value = empty_audience()
    for key in value:
        if key.endswith('_scope'): value[key]='unspecified'  # Legacy parser sentinel; converted before return.
    for raw in items or []:
        item = raw.model_dump() if hasattr(raw,'model_dump') else dict(raw)
        kind, text = item.get('kind'), str(item.get('value') or '').strip()
        source = str(item.get('source_text') or '')
        key = {'grade':'grades','department':'departments','enrollment_status':'enrollment_statuses','student_level':'student_levels'}.get(kind)
        if not key or not text: continue
        value['evidence'].append({'field':key,'source_text':source or text})
        scope = {'grade':'grade_scope','department':'department_scope','enrollment_status':'enrollment_scope','student_level':'student_level_scope'}.get(kind)
        if scope and value[scope] == 'unresolved':
            continue
        if kind == 'grade':
            compact = re.sub(r'\s+', '', text)
            if compact in {'전체','전학년','전체학년','모든학년'}:
                if value['grades']: value[scope]='unresolved'
                else: value[scope]='all'
                continue
            if re.fullmatch(r'[1-4](?:학년)?(?:[~∼～–-][1-4](?:학년)?|(?:[,·/][1-4](?:학년)?)*)',compact):
                numbers = [int(n) for n in re.findall('[1-4]',compact)]
                if re.search('[~∼～–-]',compact):
                    if numbers[0]>numbers[-1]: value[scope]='unresolved';continue
                    numbers=list(range(numbers[0],numbers[-1]+1))
                if value[scope]=='all': value[scope]='unresolved'
                else: value['grades'].extend(numbers);value[scope]='specified'
                continue
        elif kind == 'department':
            code = DEPARTMENT_ALIASES.get(text)
            if code: value['department_codes'].append(code);value[scope]='specified';continue
        elif kind == 'student_level':
            code = next((code for code,label in STUDENT_LEVEL_LABELS.items() if text in {label,code}),None)
            if code: value['student_levels'].append(code);value[scope]='specified';continue
        elif kind == 'enrollment_status':
            code = next((code for code,label in ENROLLMENT_LABELS.items() if text==label),None)
            if code: value['enrollment_statuses'].append(code);value[scope]='specified';continue
        if scope: value[scope]='unresolved'
    for scope,key in [('grade_scope','grades'),('department_scope','department_codes'),('enrollment_scope','enrollment_statuses'),('student_level_scope','student_levels')]:
        if value[scope] != 'specified': value[key]=[]
    return stored_audience(value)


def stored_audience(value):
    """Read older canonical snapshots without treating free text as categories.

    Old originals/revisions stay intact; new writes use the closed schema.
    This compatibility adapter is never used to accept a new model response.
    """
    value = dict(value)
    value.setdefault('student_level_scope','all')
    value.setdefault('student_levels',[])
    value.pop('eligibility',None)
    value.pop('unresolved',None)
    value['evidence'] = [{k:v for k,v in e.items() if k != 'confidence'} for e in value.get('evidence',[]) if e.get('field') in {'grades','departments','enrollment_statuses','student_levels'}]
    for scope,key in [('grade_scope','grades'),('department_scope','department_codes'),('enrollment_scope','enrollment_statuses'),('student_level_scope','student_levels')]:
        if value.get(scope) != 'specified': value[scope]='all';value[key]=[]
    return NormalizedAudience.model_validate(value)


def with_source_department(value, department=None, source_name=None):
    """A department board defines the effective department independently of LLM text."""
    result = stored_audience(value.model_dump() if isinstance(value,NormalizedAudience) else value)
    code = DEPARTMENT_ALIASES.get(department)
    if code:
        result.department_scope='specified'
        result.department_codes=[code]
        result.evidence=[e for e in result.evidence if e.field!='departments'][:39]
        result.evidence.append(AudienceEvidence(field='departments',source_text='수집 게시판 기준: '+(source_name or department)))
    return result


def audience_rows(value):
    """Compatibility projection for existing SQL consumers; canonical data stays typed."""
    value = value if isinstance(value,NormalizedAudience) else NormalizedAudience.model_validate(value)
    rows=[]
    def add(kind, text, field):
        evidence=[e for e in value.evidence if e.field==field]
        rows.append({'kind':kind,'value':text,'source_text':'\n'.join(dict.fromkeys(e.source_text for e in evidence))[:800]})
    if value.grade_scope=='specified':
        for grade in value.grades: add('grade',f'{grade}학년','grades')
    if value.department_scope=='specified':
        for code in value.department_codes:
            add('department',DEPARTMENTS[code],'departments')
            if code=='software': add('department','소프트웨어학과','departments')
    if value.student_level_scope=='specified':
        for level in value.student_levels: add('student_level',STUDENT_LEVEL_LABELS[level],'student_levels')
    if value.enrollment_scope=='specified':
        for status in value.enrollment_statuses: add('enrollment_status',ENROLLMENT_LABELS[status],'enrollment_statuses')
    return rows


def audience_filters(student_levels=None, enrollment_statuses=None):
    """Empty selection means all; missing stored restrictions also match all."""
    result=[]
    for kind,selected,labels in [('student_level',student_levels,STUDENT_LEVEL_LABELS),('enrollment_status',enrollment_statuses,ENROLLMENT_LABELS)]:
        if selected is None: continue
        if not isinstance(selected,list) or any(not isinstance(code,str) or code not in labels for code in selected):
            raise ValueError(f'잘못된 {kind} 조회 값입니다.')
        if selected: result.append((kind,[labels[code] for code in dict.fromkeys(selected)]))
    return result
