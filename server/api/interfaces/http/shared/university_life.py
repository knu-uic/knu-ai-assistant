"""Read-only university-life catalog for student clients. No manager operations."""
from functools import partial
from typing import Literal

import anyio
from fastapi import APIRouter, HTTPException, Query, Request
from pydantic import BaseModel, Field

from api.ratelimit import limiter, user_or_ip
from config import RATE_LIMIT_READ
from crawlers.registry import academic_sources
from db.university_life import list_documents, read_document

router = APIRouter(prefix="/university-life", tags=["university-life"])


class DocumentItem(BaseModel):
    content_id: int
    title: str
    url: str
    year_label: str | None = None
    admission_year_start: int | None = None
    admission_year_end: int | None = None
    range_status: str | None = None
    original_url: str | None = None


class DocumentGroup(BaseModel):
    key: str
    title: str
    department: str | None = None
    documents: list[DocumentItem]


class UniversityLifePage(BaseModel):
    groups: list[DocumentGroup] = Field(default_factory=list)
    departments: list[str] = Field(default_factory=list)
    page: int | None = None
    total_pages: int | None = None


class Attachment(BaseModel):
    attachment_id: int
    filename: str
    download_url: str


class DocumentDetail(BaseModel):
    content_id: int
    title: str
    url: str
    original_url: str
    document_type: Literal["curriculum", "guide"] = "guide"
    page_image_url: str | None = None
    html: str
    text: str
    attachments: list[Attachment] = Field(default_factory=list)


@router.get("", response_model=UniversityLifePage)
@limiter.limit(RATE_LIMIT_READ, key_func=user_or_ip)
async def catalog(request: Request,
                  document_type: Literal["curriculum", "guide"] = "curriculum",
                  department: str | None = Query(None, max_length=100),
                  page: int | None = Query(None, ge=1)):
    sources = academic_sources(document_type)
    by_code = {source["code"]: source for source in sources}
    rows = await anyio.to_thread.run_sync(partial(list_documents, list(by_code), department))
    groups = {}
    for row in rows:
        source = by_code.get(row["source_code"])
        if source is None:
            continue
        key = source["code"] if document_type == "curriculum" else str(row["content_id"])
        if key not in groups:
            groups[key] = DocumentGroup(key=key, title=source["name"] if document_type == "curriculum" else row["title"],
                                        department=source["department"], documents=[])
        groups[key].documents.append(DocumentItem.model_validate(row))
    items = list(groups.values())
    total_pages = None
    if document_type == "guide" and page is not None:
        page_size = 10
        total_pages = (len(items) + page_size - 1) // page_size
        page = min(page, max(total_pages, 1))
        start = (page - 1) * page_size
        items = items[start:start + page_size]
    else:
        page = None
    return UniversityLifePage(groups=items, page=page, total_pages=total_pages,
        departments=sorted({s["department"] for s in sources if s["department"] and s["department"] != "공통"}))


@router.get("/{content_id}", response_model=DocumentDetail)
@limiter.limit(RATE_LIMIT_READ, key_func=user_or_ip)
async def detail(request: Request, content_id: int):
    document = await anyio.to_thread.run_sync(partial(read_document, content_id,
        [source["code"] for source in academic_sources()]))
    if document is None:
        raise HTTPException(404, "저장된 대학생활 자료가 없습니다.")
    return document
