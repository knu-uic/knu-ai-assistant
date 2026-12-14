"""Current-user transport schemas."""

from typing import Annotated, List, Optional

from pydantic import AfterValidator, BaseModel, ConfigDict, Field, field_validator

from db.documents import NOTICE_CATEGORIES
from notice_metadata import canonical_department_name


def _normalize_keyword(raw: str) -> str:
    keyword = " ".join(raw.split())
    if "\x00" in keyword or not 1 <= len(keyword.encode("utf-16-le")) // 2 <= 40:
        raise ValueError("관심 키워드는 1~40자로 입력해주세요.")
    return keyword


InterestKeyword = Annotated[str, Field(max_length=40), AfterValidator(_normalize_keyword)]
MAX_INTERESTS = 15


class NoticeAlertFilter(BaseModel):
    model_config = ConfigDict(extra="forbid")
    # A null selection follows the profile, while an empty list matches every value.
    departments: list[Annotated[str, Field(min_length=1, max_length=100)]] | None = Field(default=None, max_length=100)
    grades: list[Annotated[int, Field(strict=True, ge=1, le=4)]] | None = Field(default=None, max_length=4)
    without_keywords: bool = False

    @field_validator("departments")
    @classmethod
    def normalize_departments(cls, departments: list[str] | None) -> list[str] | None:
        if departments is None:
            return None
        if any(not name.strip() or "\x00" in name for name in departments):
            raise ValueError("학과 이름을 확인해주세요.")
        return sorted({canonical_department_name(name.strip()) for name in departments})

    @field_validator("grades")
    @classmethod
    def sort_grades(cls, grades: list[int] | None) -> list[int] | None:
        return sorted(set(grades)) if grades is not None else None


class InterestSettingsUpdate(BaseModel):
    model_config = ConfigDict(extra="forbid")
    revision: int = Field(ge=0, lt=2**53)
    keywords: list[InterestKeyword] = Field(max_length=MAX_INTERESTS)
    categories: list[str] | None = Field(default=None, max_length=len(NOTICE_CATEGORIES))
    alert_filter: NoticeAlertFilter | None = None

    @field_validator("keywords")
    @classmethod
    def deduplicate_keywords(cls, keywords: list[str]) -> list[str]:
        unique = {}
        for word in keywords:
            unique.setdefault(word.lower(), word)
        return list(unique.values())

    @field_validator("categories")
    @classmethod
    def normalize_categories(cls, categories: list[str] | None) -> list[str] | None:
        if categories is None:
            return None
        if any(category not in NOTICE_CATEGORIES for category in categories):
            raise ValueError("지원하지 않는 공지 카테고리입니다.")
        return [category for category in NOTICE_CATEGORIES if category in categories]


class InterestSettings(BaseModel):
    revision: int
    keywords: List[str]
    categories: list[str] = Field(default_factory=list)
    alert_filter: NoticeAlertFilter = Field(default_factory=NoticeAlertFilter)


class MeProfile(BaseModel):
    academic_sync: bool = False
    student_id: Optional[str] = None
    name: Optional[str] = None
    major: Optional[str] = None
    year: Optional[int] = None
    admission_year: Optional[int] = None
    interest_settings: Optional[InterestSettings] = None
    favorite_courses: List[str] = []
    portal_linked: bool = False
    portal_syncing: bool = False
    sync_stage: Optional[str] = None
    portal_sync_error: Optional[str] = None
    lms_sync_error: Optional[str] = None
    lms_linked: bool = False


class TimetableResponse(BaseModel):
    # 포털 시간표 원본 JSON 구조를 그대로 전달 (없으면 null).
    timetable: Optional[list] = None


class PortalDataResponse(BaseModel):
    grade_distribution: Optional[dict] = None
    cumulative_grades: Optional[dict] = None
    graduation_credits: Optional[dict] = None


class LmsTask(BaseModel):
    id: int
    task_type: str
    title: str
    course_name: Optional[str] = None
    due_date: Optional[str] = None
    progress: Optional[int] = None
    url: Optional[str] = None
    is_done: bool = False


class LmsTasksResponse(BaseModel):
    tasks: List[LmsTask] = []


class LmsCourse(BaseModel):
    course_id: int
    course_name: str


class LmsCoursesResponse(BaseModel):
    courses: List[LmsCourse] = []


class FavoritesRequest(BaseModel):
    favorite_courses: List[str] = []


class TaskDoneRequest(BaseModel):
    is_done: bool


class RecommendationCandidate(BaseModel):
    title: str
    url: str
    summary: Optional[str] = None
    category: Optional[str] = None
    d_label: Optional[str] = None
    days_left: Optional[int] = None
    posted_at: Optional[str] = None
    end_date: Optional[str] = None
    search_text: str
    department: Optional[str] = None
    target: List[str] = []


class DeadlineItem(BaseModel):
    title: str
    url: str
    category: Optional[str] = None
    end_date: str
    d_label: Optional[str] = None
    days_left: int


class HomeResponse(BaseModel):
    candidates: List[RecommendationCandidate] = []
    deadlines: List[DeadlineItem] = []
