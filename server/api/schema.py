from datetime import date
from typing import Literal

from pydantic import BaseModel, Field, ConfigDict, field_validator, model_validator
from notice_metadata import NormalizedAudience


NoticeCategory = Literal["장학", "수강", "취업(진로)", "행사(공모전)", "일반(기타)"]
NoticePeriodKind = Literal[
    "application",
    "document_submission",
    "result_announcement",
    "event",
    "registration",
    "payment",
    "other",
]
NoticeAudienceKind = Literal[
    "department",
    "grade",
    "enrollment_status",
    "student_level",
    "eligibility",
]

class NoticePeriodSchema(BaseModel):
    model_config = ConfigDict(extra="forbid")
    kind: NoticePeriodKind = Field(description="일정의 의미")
    starts_on: str | None = Field(
        default=None, pattern=r"^\d{4}-\d{2}-\d{2}$",
        description="시작일 yyyy-mm-dd. 원문에 없으면 null",
    )
    ends_on: str | None = Field(
        default=None, pattern=r"^\d{4}-\d{2}-\d{2}$",
        description="종료일 yyyy-mm-dd. 원문에 없으면 null",
    )
    source_text: str = Field(
        max_length=800,
        description="이 일정을 추출한 원문 문장. 필요한 원문 구절만 짧게 인용",
    )
    inferred_year: bool = Field(
        default=False,
        description="원문에 연도가 없어 게시연도로 보정해야 하면 true",
    )


    @field_validator('starts_on', 'ends_on')
    @classmethod
    def valid_date(cls, value):
        if value is not None: date.fromisoformat(value)
        return value

    @model_validator(mode='after')
    def ordered(self):
        if self.starts_on is None and self.ends_on is None:
            raise ValueError('일정에는 시작일 또는 종료일이 필요합니다. 원문에 두 날짜가 모두 없으면 해당 일정을 생략하세요.')
        if self.starts_on and self.ends_on and self.ends_on < self.starts_on:
            raise ValueError('종료일은 시작일 이후여야 합니다.')
        return self


class NoticeAudienceSchema(BaseModel):
    kind: NoticeAudienceKind = Field(description="대상 조건 종류")
    value: str = Field(max_length=800, description="정규화한 대상 조건")
    source_text: str = Field(
        max_length=800,
        description="대상 조건의 원문 근거. 필요한 원문 구절만 짧게 인용",
    )


class RefinementSchema(BaseModel):
    """LLM native JSON Schema; free-text audience values are forbidden."""
    model_config = ConfigDict(extra="forbid")

    summary: str = Field(
        max_length=700,
        description=(
            "공지의 핵심 내용을 2~3문장으로 요약한다. "
            "대상, 기간, 장소, 신청/참여 방법, 혜택이 명시되어 있으면 포함하고 "
            "본문에 없는 사실은 추가하지 않는다."
        )
    )
    category: NoticeCategory = Field(description="글의 대표 대분류 카테고리")
    periods: list[NoticePeriodSchema] = Field(
        default_factory=list,
        max_length=1,
        description="날짜가 있는 대표 일정 0~1건. 신청·제출 날짜가 모두 없으면 해당 일정을 생략한다. 다른 대표 일정도 없으면 빈 배열을 사용한다.",
    )
    audience: NormalizedAudience = Field(description="정규화 대상. grades는 문자열이 아닌 정수 배열이며, 학과·재학 상태는 허용된 코드만 사용한다.")


class MetadataSchema(BaseModel):
    """수집 파이프라인이 저장 단계에 넘기는 정규화 공지."""

    title: str = Field(description="게시판 글 제목")
    content: str = Field(description="게시판 글 본문 원본")
    summary: str
    category: NoticeCategory
    periods: list[NoticePeriodSchema] = Field(default_factory=list, max_length=1)
    audiences: list[NoticeAudienceSchema] = Field(default_factory=list)

    audience: NormalizedAudience | None = None

    # v2 저장 전환 동안 기존 조회 계약을 유지하기 위해 구조화 필드에서 계산한다.
    target: list[str] = Field(default_factory=list)
    start_date: str | None = None
    end_date: str | None = None

    url: str = Field(description="게시글 URL")
