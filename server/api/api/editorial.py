"""Admin-only draft/publish contracts. No generated HTML is trusted."""
from datetime import date
import re
from typing import Literal
from schema import NoticeAudienceKind, NoticePeriodKind
from notice_metadata import NormalizedAudience, legacy_audience, audience_rows
from notice_deadlines import representative_period
from bs4 import BeautifulSoup
from pydantic import BaseModel, ConfigDict, Field, model_validator


class AssetEdit(BaseModel):
    model_config = ConfigDict(extra='forbid')
    id: int
    editor: dict


class CurriculumEdit(BaseModel):
    model_config = ConfigDict(extra='forbid')
    admission_year_start: int = Field(ge=1900, le=2200)
    admission_year_end: int | None = Field(default=None, ge=1900, le=2200)
    admission_type: Literal['freshman', 'transfer'] = 'freshman'

    @model_validator(mode='after')
    def ordered(self):
        if self.admission_year_end is not None and self.admission_year_end < self.admission_year_start:
            raise ValueError('종료 입학연도는 시작 입학연도 이후여야 합니다.')
        return self


class AudienceEdit(BaseModel):
    model_config = ConfigDict(extra='forbid', str_strip_whitespace=True)
    kind: NoticeAudienceKind
    value: str = Field(min_length=1, max_length=800)
    source_text: str = Field(default='', max_length=800)


class PeriodEdit(BaseModel):
    model_config = ConfigDict(extra='forbid')
    kind: NoticePeriodKind
    starts_on: date | None = None
    ends_on: date | None = None
    source_text: str = Field(default='', max_length=800)
    inferred_year: bool = False

    @model_validator(mode='after')
    def ordered(self):
        if self.starts_on is None and self.ends_on is None:
            raise ValueError('일정의 시작일 또는 종료일을 입력하세요.')
        if self.starts_on and self.ends_on and self.ends_on < self.starts_on:
            raise ValueError('종료일은 시작일 이후여야 합니다.')
        return self


def without_retired_metadata(value):
    if not isinstance(value,dict): return value
    value = dict(value)
    value.pop('application', None)  # Old drafts/clients must not reintroduce retired extraction.
    for key in ('periods','audiences'):
        if isinstance(value.get(key),list):
            value[key] = [{k:v for k,v in row.items() if k != 'confidence'} if isinstance(row,dict) else row for row in value[key]]
    if isinstance(value.get('audience'),dict):
        value['audience'] = dict(value['audience'])
        if isinstance(value['audience'].get('evidence'),list):
            value['audience']['evidence'] = [{k:v for k,v in row.items() if k != 'confidence'} if isinstance(row,dict) else row for row in value['audience']['evidence']]
    return value


def normalize_saved_notice_metadata(value):
    value = without_retired_metadata(value)
    if isinstance(value, dict) and len(value.get("periods") or []) > 1:
        value["periods"] = [representative_period(value["periods"])]
    return value


class NoticeMetadataEdit(BaseModel):
    model_config = ConfigDict(extra='forbid')
    posted_at: date | None = None
    audience: NormalizedAudience | None = None
    audiences: list[AudienceEdit] = Field(default_factory=list, max_length=100)
    periods: list[PeriodEdit] = Field(default_factory=list, max_length=1)

    @model_validator(mode='before')
    @classmethod
    def discard_retired_fields(cls, value):
        return without_retired_metadata(value)

    @model_validator(mode='after')
    def normalize_audience(self):
        # Compatibility is confined to old admin requests, never model responses.
        self.audience = self.audience or legacy_audience(self.audiences)
        self.audiences = [AudienceEdit(**row) for row in audience_rows(self.audience)]
        return self


class DocumentEdit(BaseModel):
    model_config = ConfigDict(extra='forbid')
    version: int = Field(ge=0)
    source_token: str = Field(min_length=64, max_length=64)
    title: str = Field(min_length=1, max_length=2000)
    summary: str = Field(default='', max_length=20000)
    body_editor: dict
    assets: list[AssetEdit] = Field(default_factory=list, max_length=500)
    curriculum: CurriculumEdit | None = None
    notice_metadata: NoticeMetadataEdit | None = None

    @model_validator(mode='after')
    def bounded_editor_json(self):
        import json
        if len(json.dumps(self.body_editor,ensure_ascii=False))>2000000:raise ValueError('문서 편집 데이터가 너무 큽니다.')
        if any(len(json.dumps(a.editor,ensure_ascii=False))>2000000 for a in self.assets):raise ValueError('첨부 편집 데이터가 너무 큽니다.')
        return self


class RevisionAction(BaseModel):
    model_config = ConfigDict(extra='forbid')
    version: int = Field(ge=0)


def editable_asset(asset):
    kind = asset['kind']
    return bool((asset.get('extra') or {}).get('document',{}).get('blocks')) and (kind in {
        'attachment_pdf','attachment_doc','attachment_docx','attachment_ppt','attachment_pptx','attachment_xls','attachment_xlsx','attachment_hwp','attachment_hwpx'
    })
