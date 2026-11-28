"""Document task contracts shared by MCP and the web/mobile model loop."""
from __future__ import annotations

import re
from typing import Annotated, Literal

from pydantic import BaseModel, BeforeValidator, ConfigDict, Field, StringConstraints, TypeAdapter, field_validator, model_validator

from api.tool_schema import object_union_schema
from notice_deadlines import NoticeStatus
from notice_metadata import canonical_department_name
from retrieval.evidence import model_search_result

_SCHOOL_ALIASES = {'knu', 'kongju national university', '공주대', '공주대학교', '국립공주대', '국립공주대학교'}


def _department(value):
    if value is None: return None
    text = str(value).strip()
    if not text or text.casefold() in _SCHOOL_ALIASES: return None
    return canonical_department_name(text)


def _departments(value):
    if not isinstance(value, list): return value
    return list(dict.fromkeys(item for raw in value if (item := _department(raw)) is not None))


def _grade(value):
    if isinstance(value, bool): raise ValueError('학년은 1–4 정수로 지정하세요.')
    if value is None or isinstance(value, int): return value
    text = str(value).strip().removesuffix('학년').strip()
    return int(text) if text in {'1', '2', '3', '4'} else value


Departments = Annotated[list[Literal['컴퓨터공학과', '소프트웨어공학과', '경영학과']],
    BeforeValidator(_departments), Field(max_length=3, description='OR across departments. Omitted/[] uses the profile department plus school-wide notices. Explicit departments override the profile.')]
Grades = Annotated[list[Annotated[Literal[1,2,3,4], BeforeValidator(_grade)]],
    Field(max_length=4, description='OR across target grades. [] means all grades; third year and above is [3,4]. Include notices without grade restrictions.')]
Categories = Annotated[list[Literal['장학', '수강', '취업(진로)', '행사(공모전)', '일반(기타)']],
    Field(max_length=5, description="OR across categories. Use the exact Korean category values, e.g. ['장학','취업(진로)']. [] means all categories.")]
Keywords = Annotated[list[Annotated[str, Field(min_length=1, max_length=80)]],
    Field(max_length=8, description='Literal key terms, phrases, or identifiers only, e.g. ["등록금"] or ["51038"]. Use [] when none apply.')]
Offset = Annotated[int, Field(ge=0, le=100000, description='Use the preceding next_offset. Restart at 0 when the question or filters change.')]
Year = Annotated[int | None, Field(ge=2000, le=2200, description='Publication year, not current grade or admission year.')]
TimeScope = Annotated[Literal['current', 'historical', 'all'], Field(description=(
    'Use historical for archived notices, or all when the requested period spans both scopes. '
    'Use current for explicitly active/current notices. When omitted, search current first; '
    'an empty first page can fall back to historical notices. If the relevant notice is still missing '
    'and older notices are in scope, search historical. '
    'Keep filters.time_scope for pagination and follow-up chunk searches.'
))]
ScheduleStatus = Annotated[NoticeStatus, Field(description=(
    'open: still accepting applications, submissions or registrations through a known deadline. '
    'in_progress: another schedule currently underway, such as an event or payment window. '
    'Use any for no schedule filter.'
))]


class TaskArguments(BaseModel):
    model_config = ConfigDict(extra='forbid')


class ListArguments(TaskArguments):
    'List notice items, SQL totals and filter metadata.'
    content_type: Literal['notice'] = 'notice'
    include_items: Annotated[bool, Field(strict=True, description='true (default): return items and metadata. false: return total and filters without listing items.')] = True
    departments: Departments = []
    grades: Grades = []
    student_levels: Annotated[list[Literal['undergraduate','graduate']],Field(max_length=2,description='OR across education levels: undergraduate or graduate. [] means all. Independent of enrollment status; include unrestricted notices.')] = []
    enrollment_statuses: Annotated[list[Literal['enrolled','on_leave','completed','graduated']],Field(max_length=4,description='OR across enrollment states: enrolled, on_leave, completed (coursework completed), graduated. [] means all; include unrestricted notices.')] = []
    categories: Categories = []
    status: ScheduleStatus = 'any'
    keywords: Keywords = []
    match_mode: Literal['all','any'] = 'all'
    time_scope: TimeScope = 'current'
    year: Year = None
    offset: Offset = 0
    limit: Annotated[int | None, Field(ge=1, le=50, description='Item limit: default 30, maximum 50. Omit when include_items=false.')] = None

    @model_validator(mode='after')
    def pagination(self):
        if not self.include_items and (self.offset or self.limit is not None):
            raise ValueError('include_items=false이면 offset·limit을 생략하세요.')
        return self


class TextLookupArguments(TaskArguments):
    'Find relevant notice and general academic-document candidates; candidates are previews, not full sources.'
    query: Annotated[str, Field(min_length=1, max_length=10000, description='Natural-language question for semantic search; retain the user question language.')]
    keywords: Keywords = []
    content_type: Literal['notice','academic','all'] = 'all'
    departments: Departments = []
    categories: Categories = []
    grades: Grades = []
    student_levels: Annotated[list[Literal['undergraduate','graduate']],Field(max_length=2,description='OR across education levels: undergraduate or graduate. [] means all. Independent of enrollment status; include unrestricted notices.')] = []
    enrollment_statuses: Annotated[list[Literal['enrolled','on_leave','completed','graduated']],Field(max_length=4,description='OR across enrollment states: enrolled, on_leave, completed (coursework completed), graduated. [] means all; include unrestricted notices.')] = []
    status: ScheduleStatus = 'any'
    time_scope: TimeScope = 'current'
    year: Year = None
    offset: Offset = 0
    limit: Annotated[int, Field(ge=1,le=10)] = 5
    max_chars: Annotated[int, Field(ge=1000,le=24000)] = 6000

    @model_validator(mode='after')
    def scope(self):
        if not self.query.strip(): raise ValueError('query는 비어 있을 수 없습니다.')
        if self.content_type != 'notice' and (self.grades or self.student_levels or self.enrollment_statuses or self.status != 'any'):
            raise ValueError('학년·일정 상태는 content_type=notice에서 사용하세요.')
        return self


class ChunkSearchArguments(TextLookupArguments):
    'Read ranked chunks within a selected document using the original query.'
    content_id: Annotated[int, Field(ge=1, description='content_id of the selected document.')]


class CurriculumLookupArguments(TaskArguments):
    'Read source pages of the curriculum applicable to a department and admission year.'
    departments: Annotated[Departments, Field(max_length=1)] = []
    admission_year: Annotated[int | None, Field(ge=1900,le=2200,description='Admission year; a 22 cohort means 2022. Omitted uses the first four digits of the authenticated student ID.')] = None
    admission_years: Annotated[list[Annotated[int, Field(ge=1900,le=2200)]], Field(max_length=100,description='Admission-year filters, maximum 100 distinct years. Each shared source page appears once with queried_admission_years; year_results.page_indices maps cohorts to pages. Use found_years/pending_years/next_queries for coverage, not page count. Alternative to admission_year. An empty list with admission_year omitted uses the authenticated student cohort.')] = []
    admission_type: Annotated[Literal['freshman','transfer'], Field(description='freshman is the default standard-entry curriculum; transfer is for transfer students. For transfer documents, use the cohort/admission year stated in the source.')] = 'freshman'
    representation: Annotated[Literal['source','search','cells'], Field(description='source=source page (default), search=header:value search projection, cells=original cell IDs, positions and merged ranges. Do not calculate using repeated numbers in the search projection.')] = 'source'
    offset: Offset = 0
    limit: Annotated[int, Field(ge=1,le=4)] = 2
    max_chars: Annotated[int, Field(ge=1000,le=120000,description='Shared character budget for unique source text. A page used by several admission years is charged once. The caller token budget may reduce the returned complete pages further.')] = 24000


    @model_validator(mode='after')
    def years(self):
        if self.admission_year is not None and self.admission_years:
            raise ValueError('admission_year와 admission_years 중 하나만 지정하세요.')
        if len(set(self.admission_years))!=len(self.admission_years):
            raise ValueError('입학연도는 중복 없이 지정하세요.')
        return self


class NoticeScope(TaskArguments):
    type: Literal['notice'] = 'notice'
    departments: Departments = []
    grades: Grades = []
    categories: Categories = []
    student_levels: list[Literal['undergraduate','graduate']] = Field(default_factory=list, max_length=2)
    enrollment_statuses: list[Literal['enrolled','on_leave','completed','graduated']] = Field(default_factory=list, max_length=4)
    status: ScheduleStatus = 'any'
    time_scope: Literal['current', 'historical', 'all'] = 'current'
    year: Year = None


class NoticeLookupScope(NoticeScope):
    keywords: Keywords = []
    match_mode: Literal['all', 'any'] = 'all'


class CurriculumScope(TaskArguments):
    type: Literal['curriculum']
    departments: Annotated[Departments, Field(max_length=1)] = []
    admission_year: int | None = Field(default=None, ge=1900, le=2200, description='Four-digit admission year. Defaults to the signed-in student’s cohort.')
    admission_years: list[Annotated[int, Field(ge=1900, le=2200)]] = Field(default_factory=list, max_length=100, description='Distinct years for multi-cohort comparisons. Use in place of admission_year.')
    admission_type: Literal['freshman', 'transfer'] = 'freshman'

    @model_validator(mode='after')
    def distinct_years(self):
        if self.admission_year is not None and self.admission_years:
            raise ValueError('admission_year와 admission_years 중 하나만 지정하세요.')
        if len(set(self.admission_years)) != len(self.admission_years):
            raise ValueError('입학연도는 중복 없이 지정하세요.')
        return self


class CurriculumLookupScope(CurriculumScope):
    table_format: Literal['labels', 'cells'] | None = Field(
        default=None, description='Only for a requested table projection. Omit for the original page.')


class AcademicScope(TaskArguments):
    type: Literal['all', 'academic']
    departments: Departments = []
    time_scope: Literal['current', 'historical', 'all'] = 'current'
    year: Year = None


class DocumentScope(TaskArguments):
    type: Literal['document']
    document_ref: str = Field(min_length=1, max_length=64, description='Document reference from a previous result.')

    @field_validator('document_ref')
    @classmethod
    def valid_reference(cls, value):
        if not re.fullmatch(r'knu:document:[1-9][0-9]{0,18}', value):
            raise ValueError('검색 결과가 반환한 KNU 문서 참조를 사용하세요.')
        return value


class DocumentsLookup(TaskArguments):
    scope: NoticeLookupScope | CurriculumLookupScope | None = None
    limit: int | None = Field(default=None, ge=0, le=50, description='Maximum items to return. Use 0 for the exact notice count only.')
    offset: Offset = 0
    max_chars: int | None = Field(default=None, ge=1000, le=120000, description='Curriculum page budget, for oversized pages.')

    @model_validator(mode='after')
    def valid_window(self):
        if isinstance(self.scope, CurriculumLookupScope):
            if self.limit is not None and not 1 <= self.limit <= 4:
                raise ValueError('교과과정 페이지 limit은 1~4입니다.')
        elif self.max_chars is not None or (self.limit == 0 and self.offset):
            raise ValueError('공지 건수는 offset 없이 조회합니다. max_chars는 교과과정에만 사용하세요.')
        return self


class DocumentsSearch(TaskArguments):
    query: Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=10000)]
    scope: NoticeScope | CurriculumScope | AcademicScope | DocumentScope | None = None
    keywords: Keywords = []
    limit: int | None = Field(default=None, ge=1, le=10)
    offset: Offset = 0
    max_chars: int | None = Field(default=None, ge=1000, le=120000)

    @model_validator(mode='after')
    def valid_window(self):
        if not isinstance(self.scope, CurriculumScope) and self.max_chars and self.max_chars > 24000:
            raise ValueError('일반 검색의 max_chars는 24000 이하입니다.')
        return self


DOCUMENT_TOOL_ARGUMENTS = {
    'knu_documents_search': TypeAdapter(DocumentsSearch),
    'knu_documents_lookup': TypeAdapter(DocumentsLookup),
}

DOCUMENT_TOOL_DESCRIPTIONS = {
    'knu_documents_lookup': (
        'List or count school notices using exact conditions. Retrieve the curriculum source when asked to show it. '
        'Latest notices: {"limit":5}. Open scholarship count: '
        '{"limit":0,"scope":{"type":"notice","categories":["장학"],"status":"open"}}. Read counts from total. '
        'For the student’s curriculum use scope={"type":"curriculum"}; department and admission year default to the profile. '
        'Use knu_documents_search for questions about curriculum requirements, names of courses, or credit amounts. '
        'Use next_arguments to continue. Pending curriculum years are unread; never substitute another year.'
    ),
    'knu_documents_search': (
        'Answer questions about curriculum requirements, courses, or credits, and find evidence in KNU notices or academic documents. '
        'Example: {"query":"장학금 신청에 필요한 서류"}. “내 교과과정에서 전공필수 몇 학점이야?” uses '
        '{"query":"전공필수 이수학점","scope":{"type":"curriculum"}} to search within the applicable cohort. '
        'Use scope.type=document with a returned '
        'document_ref for a focused search. Cite sufficient evidence and use documents_read with source_ref '
        'or table_ref when the original is needed; use original_table_ref to read the whole table. '
        'Use next_arguments or historical_search_arguments to continue.'
    ),
}


def document_tool_schema(adapter: TypeAdapter) -> dict:
    """Show scope fields inline for providers that only inspect object properties."""
    def compact(value):
        if isinstance(value, list):
            return [compact(item) for item in value]
        if not isinstance(value, dict):
            return value
        return {key: compact(item) for key, item in value.items()
                if key != 'title' and not (key == 'default' and item is None)}

    schema = compact(adapter.json_schema())
    scope = schema['properties']['scope']
    definitions = schema.pop('$defs')
    variants = [item for item in scope['anyOf'] if '$ref' in item]
    flattened = object_union_schema({'$defs': definitions, 'anyOf': variants})
    tags = []
    for variant in flattened['properties']['type']['anyOf']:
        tags.extend(variant['enum'] if 'enum' in variant else [variant['const']])
    flattened['properties']['type'] = {'type': 'string', 'enum': tags, 'default': 'notice'}
    if '$defs' in flattened:
        schema['$defs'] = flattened.pop('$defs')
    schema['properties']['scope'] = flattened
    return schema


def search_tool_result(args: TextLookupArguments, result: dict) -> dict:
    """Share ranked search previews and optional evidence lookups across clients."""
    if 'candidates' in result:
        result = model_search_result(result)
    if (not isinstance(args, ChunkSearchArguments) and not args.offset
            and 'time_scope' not in args.model_fields_set and args.content_type != 'academic'
            and result['filters']['time_scope'] == 'current'):
        result = {**result, 'historical_search_arguments': {
            **args.model_dump(exclude_unset=True), 'time_scope': 'historical',
        }}
    return result
