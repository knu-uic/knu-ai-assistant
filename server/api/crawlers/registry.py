from typing import Any, Literal

from crawlers.methods.curriculum_page import CurriculumCrawler
from crawlers.methods.static_page import StaticPageCrawler
from crawlers.sites.academic import ACADEMIC_CRAWLERS, ACADEMIC_CRAWLER_MAP
from crawlers.sites.notice import NOTICE_CRAWLERS, NOTICE_CRAWLER_MAP

CRAWLER_MAP = {**NOTICE_CRAWLER_MAP, **ACADEMIC_CRAWLER_MAP}
CRAWLERS = [*NOTICE_CRAWLERS, *ACADEMIC_CRAWLERS]


def manual_collection_scope(crawler: Any) -> Literal["source", "notice"] | None:
    if isinstance(crawler, (CurriculumCrawler, StaticPageCrawler)):
        return "source"
    return "notice" if hasattr(crawler, "crawl_detail") else None


def academic_sources(document_type=None):
    """Manager choices come from installed crawlers, never seeded sample rows."""
    return [{"code": c.SOURCE_CODE, "name": c.SOURCE_NAME, "page_url": c.config.page_url,
             "department": c.DEPARTMENT, "academic_type": c.ACADEMIC_TYPE}
            for c in ACADEMIC_CRAWLERS
            if document_type is None or c.ACADEMIC_TYPE == document_type]


def collection_sources():
    """One catalog for runnable sources and the manager's collection tree."""
    result = []
    for crawler in CRAWLERS:
        if crawler.KIND == 'academic':
            path = ['academic', crawler.ACADEMIC_TYPE]
        else:
            path = ['notice', 'department' if crawler.DEPARTMENT not in (None, '공통') else 'school']
        result.append({'code': crawler.SOURCE_CODE, 'name': crawler.SOURCE_NAME,
                       'paged': hasattr(crawler, 'detect_total_pages'), 'kind': crawler.KIND,
                       'department': crawler.DEPARTMENT, 'group_path': path})
    return result

__all__ = [
    "NOTICE_CRAWLERS",
    "ACADEMIC_CRAWLERS",
    "CRAWLERS",
    "CRAWLER_MAP",
]
