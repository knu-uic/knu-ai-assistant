"""Bounded mobile-origin school data. Authentication supplies the actual account owner."""
from urllib.parse import urlsplit
from datetime import date
from typing import Annotated, Literal

from pydantic import AfterValidator, BaseModel, ConfigDict, Field, field_validator, model_validator


class PortalModel(BaseModel):
    model_config = ConfigDict(extra="forbid")


class PortalGrid(PortalModel):
    title: str = Field(max_length=100)
    columns: list[str] = Field(min_length=1, max_length=100)
    rows: list[list[str]] = Field(max_length=3000)

    @model_validator(mode="after")
    def validate_rows(self):
        if any(len(c) > 200 for c in self.columns) or any(
            len(row) != len(self.columns) or any(len(v) > 4000 for v in row)
            for row in self.rows
        ):
            raise ValueError("Invalid portal table dimensions or cell length")
        return self


class PortalLocation(PortalModel):
    frame_url: str = Field(max_length=500)

    @field_validator("frame_url")
    @classmethod
    def school_location(cls, value):
        url = urlsplit(value)
        host = url.hostname or ""
        if url.scheme != "https" or not (host == "kongju.ac.kr" or host.endswith(".kongju.ac.kr")) or url.username or url.password:
            raise ValueError("Invalid school page location")
        return value


class PortalTimetableTerm(PortalModel):
    year: int = Field(ge=1000, le=9999)
    semester: int = Field(ge=1, le=4)


class PortalTimetable(PortalLocation):
    term: PortalTimetableTerm | None = None
    frame_name: str = Field(max_length=100)
    rows: list[list[str]] = Field(min_length=1, max_length=100)

    @field_validator("rows")
    @classmethod
    def valid_timetable(cls, value):
        width = len(value[0])
        if not 1 <= width <= 20 or any(len(row) != width or any(len(v) > 4000 for v in row) for row in value):
            raise ValueError("Invalid timetable dimensions")
        return value


class PortalGrades(PortalLocation):
    grids: dict[str, PortalGrid] = Field(max_length=10)
    summary: list[list[str]] | None = Field(default=None, max_length=100)

    @field_validator("summary")
    @classmethod
    def valid_summary(cls, value):
        if value and any(len(row) != 2 or any(len(v) > 1000 for v in row) for row in value):
            raise ValueError("Invalid grade summary")
        return value


class DeviceLmsCourse(PortalModel):
    course_id: int = Field(gt=0)
    course_name: str = Field(min_length=1, max_length=200)


def _school_lms_url(value: str) -> str:
    url = urlsplit(value)
    if url.scheme != "https" or url.hostname != "knulms.kongju.ac.kr" or url.username or url.password:
        raise ValueError("Invalid LMS item URL")
    return value


SchoolLmsUrl = Annotated[str, Field(max_length=2000), AfterValidator(_school_lms_url)]


class DeviceLmsTask(PortalModel):
    id: int
    external_id: str = Field(min_length=1, max_length=200)
    task_type: Literal["assignment", "quiz", "notice", "lecture"]
    title: str = Field(min_length=1, max_length=2000)
    course_name: str | None = Field(default=None, max_length=200)
    due_date: date | None = None
    progress: int | None = Field(default=None, ge=0, le=100)
    url: SchoolLmsUrl | None = None
    is_done: bool = False


class DeviceTodoItem(PortalModel):
    key: str = Field(min_length=1, max_length=250)
    id: int | None = None
    task_type: Literal["assignment", "quiz", "lecture", "report"]
    title: str = Field(min_length=1, max_length=2000)
    course_id: int = Field(gt=0)
    course_name: str = Field(min_length=1, max_length=200)
    due_date: date | None = None
    deadline_at: int | None = Field(default=None, ge=0, le=253402300799999)
    progress: int | None = Field(default=None, ge=0, le=100)
    url: SchoolLmsUrl | None = None
    is_done: bool = False
    is_submitted: bool | None = None


class DeviceLmsData(PortalModel):
    courses: list[DeviceLmsCourse] = Field(max_length=1000)
    tasks: list[DeviceLmsTask] = Field(max_length=5000)
    favorite_courses: list[str] = Field(default_factory=list, max_length=1000)
    deleted_ids: list[str] = Field(default_factory=list, max_length=5000)

    @model_validator(mode="after")
    def unique_items(self):
        if len({t.external_id for t in self.tasks}) != len(self.tasks) or len({t.id for t in self.tasks}) != len(self.tasks):
            raise ValueError("Duplicate LMS tasks")
        if len({c.course_id for c in self.courses}) != len(self.courses):
            raise ValueError("Duplicate LMS courses")
        if any(len(v) > 500 for v in self.favorite_courses) or any(len(v) > 200 for v in self.deleted_ids):
            raise ValueError("LMS preference exceeds size limit")
        return self


class DevicePortalData(PortalModel):
    student_id: str = Field(pattern=r"^[0-9]{5,20}$")
    name: str = Field(min_length=1, max_length=50)
    major: str = Field(min_length=1, max_length=100)
    year: int = Field(ge=0, le=12)
    timetable: list[PortalTimetable] | None = Field(default=None, max_length=10)
    grade_distribution: PortalGrades | None = None
    cumulative_grades: PortalGrades | None = None
    graduation_credits: dict | None = None
    synced_at: int = Field(ge=0, le=9223372036854775807)
    warnings: list[str] = Field(default_factory=list, max_length=6)
    lms: DeviceLmsData | None = None
    todo_items: list[DeviceTodoItem] | None = Field(default=None, max_length=10000)

    @model_validator(mode="after")
    def unique_todo_items(self):
        if self.todo_items is not None and len({item.key for item in self.todo_items}) != len(self.todo_items):
            raise ValueError("Duplicate to-do items")
        return self

    @field_validator("graduation_credits")
    @classmethod
    def valid_credits(cls, value):
        count = 0
        def walk(node, depth=0):
            nonlocal count
            count += 1
            if depth > 6 or count > 1000:
                raise ValueError("Graduation data exceeds size limit")
            if isinstance(node, dict):
                if any(not isinstance(k, str) or len(k) > 100 for k in node):
                    raise ValueError("Invalid graduation category")
                for child in node.values():
                    walk(child, depth + 1)
            elif not isinstance(node, str) or len(node) > 100:
                raise ValueError("Invalid graduation credit value")
        if value is not None:
            walk(value)
        return value

    @field_validator("warnings")
    @classmethod
    def bounded_warnings(cls, value):
        if any(len(v) > 300 for v in value):
            raise ValueError("Warning exceeds size limit")
        return value
