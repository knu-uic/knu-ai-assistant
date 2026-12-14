import sitecustomize  # noqa: F401  # project-level pycache routing

from dataclasses import dataclass
from datetime import date, datetime
from itertools import chain
from typing import Callable

from crawlers import CRAWLERS
from crawlers.methods.board_notice import CrawlPageScope
from crawlers.registry import manual_collection_scope
from pipelines.refine import refine
from db import (
    init_db,
    archive_documents,
    sync_pinned_urls,
    upsert_source,
    insert_document,
    insert_assets,
    insert_chunks,
    document_is_current,
    select_crawl_records,
    save_crawl_checkpoint,
    load_crawl_checkpoints,
    save_crawl_attachment_checkpoint,
    load_crawl_detail_checkpoints,
    mark_crawl_url_stage,
    mark_crawl_url_completed,
    mark_crawl_url_failed,
    upsert_extraction_review,
    clear_extraction_review,
    delete_documents_by_source,
)
from embedding.embed import embed_document_chunks


def _parse_posted_date(raw: str | None) -> date | None:
    """크롤러가 수집한 원본 등록일 문자열을 date로 변환. 실패하면 None.

    공주대 사이트들이 흔히 쓰는 'YYYY.MM.DD', 'YYYY-MM-DD', 'YYYY/MM/DD'(+ 선택적 시각) 형태를 흡수한다.
    """
    if not raw:
        return None
    s = raw.strip()
    if not s or "찾을 수 없음" in s:
        return None
    # 시각이 붙어 있으면 날짜 부분만 사용
    s = s.split()[0]
    s = s.replace(".", "-").replace("/", "-").rstrip("-")
    try:
        return datetime.strptime(s, "%Y-%m-%d").date()
    except ValueError:
        pass
    try:
        y, m, d = (int(p) for p in s.split("-"))
        return date(y, m, d)
    except (ValueError, TypeError):
        return None


@dataclass(frozen=True)
class CrawlOptions:
    mode: str = "all"
    start_page: int = 1
    end_page: int | None = None
    recent_days: int = 7
    source_codes: tuple[str, ...] = ()
    notice_urls: tuple[str, ...] = ()  # Internal durable-job resume, independent of list-page movement.

    @classmethod
    def from_value(cls, value: dict | None) -> "CrawlOptions":
        if not value:
            return cls()
        return cls(
            mode=str(value.get("mode") or "all"),
            start_page=max(1, int(value.get("start_page") or 1)),
            end_page=(
                max(1, int(value["end_page"]))
                if value.get("end_page") is not None
                else None
            ),
            recent_days=max(0, int(value.get("recent_days") or 7)),
            source_codes=tuple(str(code) for code in value.get("source_codes") or ()),
            notice_urls=tuple(str(url) for url in value.get("notice_urls") or ()),
        )


def _resume_detail_urls(crawler, urls, checkpoints, persist, *, on_progress=None, registered=None):
    """Resume known URLs even if a long analysis moved them off the list page."""
    from db.document_jobs import DocumentPending, resume_notice
    for url in urls:
        if url not in checkpoints and url not in (registered or {}):
            continue  # Never send an arbitrary URL to a different source crawler.
        try:
            resume_notice(url)
            mark_crawl_url_stage(url, "collecting", "본문·첨부파일 수집 중")
            if on_progress:
                on_progress({"event": "notice_status", "source_code": crawler.SOURCE_CODE,
                    "url": url, "title": (registered or {}).get(url, {}).get("title"),
                    "status": "processing", "stage": "본문·첨부파일 수집 중"})
            item = crawler.crawl_detail(url, is_pinned=(registered or {}).get(url, {}).get("is_pinned", False),
                detail_checkpoint=checkpoints.get(url), on_attachment_checkpoint=save_crawl_attachment_checkpoint,
                on_progress=on_progress)
        except DocumentPending:
            continue
        except Exception as error:
            mark_crawl_url_failed(url, f"{type(error).__name__}: {error}")
            continue
        persist(item)
        yield item


def run_ingest(
    options: dict | CrawlOptions | None = None,
    *,
    on_progress: Callable[[dict], None] | None = None,
) -> dict:
    """전체 크롤러 증분 수집 1회. 합산 카운트를 반환한다(워커 로그·모니터링용).

    DB에 이미 있는 글은 should_skip으로 건너뛰므로 반복 실행해도 안전하다.
    """
    options = options if isinstance(options, CrawlOptions) else CrawlOptions.from_value(options)
    init_db()
    selected_crawlers = [
        crawler for crawler in CRAWLERS
        if not options.source_codes or crawler.SOURCE_CODE in options.source_codes
    ]
    total = {"crawled": 0, "inserted": 0, "skipped": 0, "dropped": 0, "review": 0}
    has_embedding_changes = False
    pinned_urls: set[str] = set()
    notice_crawlers = [crawler for crawler in selected_crawlers if crawler.KIND == "notice"] if not options.notice_urls else []
    if notice_crawlers:
        for crawler in notice_crawlers:
            collect_pinned_urls = getattr(crawler, "collect_pinned_urls", None)
            if collect_pinned_urls:
                try:
                    pinned_urls.update(collect_pinned_urls())
                except Exception as e:
                    print(f"  ⚠️ 고정 공지 수집 실패 [{crawler.SOURCE_CODE}] — {type(e).__name__}: {e}")
        sync_pinned_urls(pinned_urls)
        archive_documents(protected_urls=pinned_urls)

    for mod in selected_crawlers:
        if on_progress:
            on_progress({
                "event": "source_status",
                "phase": "source",
                "source_code": mod.SOURCE_CODE,
                "source_name": mod.SOURCE_NAME,
                "status": "processing",
            })
        source_id = upsert_source(
            code=mod.SOURCE_CODE,
            name=mod.SOURCE_NAME,
            kind=mod.KIND,
            department=mod.DEPARTMENT,
            base_url=mod.BASE_URL,
        )
        print(f"[{mod.SOURCE_CODE}] source 등록 완료 (id={source_id})")

        print(f"1. 크롤링 시작: {mod.SOURCE_NAME}")
        # should_skip을 넘기면 크롤러가 DB에 이미 있는 글의 상세 진입·OCR 자체를 건너뜀.
        crawled_count = 0
        inserted_count = 0
        skipped_count = 0
        dropped_count = 0
        review_count = 0

        uses_url_registry = hasattr(mod, "detect_total_pages")
        if options.notice_urls and not uses_url_registry:
            raise ValueError("개별 수집은 상세 URL을 지원하는 게시판에서만 가능합니다.")
        crawl_kwargs = {}
        resumed_items: list[dict] = []
        if uses_url_registry:
            resumed_items = load_crawl_checkpoints(source_id, options.notice_urls) if options.notice_urls else load_crawl_checkpoints(source_id)
            detail_checkpoints = load_crawl_detail_checkpoints(source_id, options.notice_urls) if options.notice_urls else load_crawl_detail_checkpoints(source_id)
            registered = None
            if options.notice_urls:
                from db.documents import reconcile_registered_notice_history, registered_detail_urls
                registered = registered_detail_urls(source_id, options.notice_urls)
                completed = [url for url, value in registered.items() if value.get('stored')]
                reconcile_registered_notice_history(completed)
                for url in completed:
                    skipped_count += 1
                    if on_progress:
                        on_progress({'event': 'notice_status', 'source_code': mod.SOURCE_CODE,
                            'url': url, 'title': registered[url].get('title'), 'status': 'skipped', 'stage': '이미 저장됨'})
                registered = {url: value for url, value in registered.items() if not value.get('stored')}
                resumed_items = [item for item in resumed_items if item["url"] in registered]
                detail_checkpoints = {url: value for url, value in detail_checkpoints.items() if url in registered}
                # Completed detail checkpoints are refined without downloading them again.
                remaining_urls = [url for url in options.notice_urls if url in registered
                    and url not in {item["url"] for item in resumed_items}]

            def persist_collected_notice(item: dict) -> None:
                """Checkpoint one completed detail before slow local inference."""
                save_crawl_checkpoint(source_id, item)
                if on_progress:
                    on_progress({
                        "event": "notice_status",
                        "source_code": mod.SOURCE_CODE,
                        "url": item["url"],
                        "title": item.get("title"),
                        "status": "ready",
                        "stage": "LLM 정제 대기",
                        "current_url": item["url"],
                        "current_title": item.get("title"),
                    })

            page_scope = CrawlPageScope(
                mode=options.mode,
                start_page=options.start_page,
                end_page=options.end_page,
                recent_days=options.recent_days,
            )
            crawl_kwargs = {
                "scope": page_scope,
                "select_records": lambda records, sid=source_id: select_crawl_records(
                    sid,
                    records,
                    recent_days=options.recent_days,
                ),
                "on_detail_failure": mark_crawl_url_failed,
                "on_detail_ready": persist_collected_notice,
                "detail_checkpoints": detail_checkpoints,
                "on_attachment_checkpoint": save_crawl_attachment_checkpoint,
                "on_progress": on_progress,
            }

        crawled_iterator = _resume_detail_urls(mod, remaining_urls, detail_checkpoints, persist_collected_notice,
            on_progress=on_progress, registered=registered) if options.notice_urls and uses_url_registry else (
            mod.crawling(**crawl_kwargs)
            if uses_url_registry
            else mod.crawling(should_skip=document_is_current)
        )
        iterator = chain(resumed_items, crawled_iterator)
        for item in iterator:
            crawled_count += 1

            if uses_url_registry:
                mark_crawl_url_stage(
                    item["url"], "refining",
                    "LLM 정제 중 · 카테고리·대상·일정·요약 분석",
                )

            if on_progress:
                on_progress({
                    "event": "notice_status",
                    "source_code": mod.SOURCE_CODE,
                    "url": item["url"],
                    "title": item.get("title"),
                    "status": "refining",
                    "stage": "LLM 정제 중 · 카테고리·대상·일정·요약 분석",
                })

            replace_by_source = bool(item.get("replace_by_source"))

            if replace_by_source:
                deleted = delete_documents_by_source(source_id)
                print(
                    f"   ↳ replace mode: 기존 문서 {deleted}건 삭제 후 최신 문서로 교체"
                )

            # 이중 안전망 — 크롤러가 should_skip을 무시해도 여기서 한 번 더 거름.
            if (
                not uses_url_registry
                and not replace_by_source
                and not item.get("refresh_existing")
                and document_is_current(item["url"])
            ):
                skipped_count += 1
                print(f"   ↳ 이미 적재됨: {item['url']}")
                continue

            # Administrator drafts and publications are never overwritten by a crawl.
            from db.documents import is_editorial_protected
            protected = is_editorial_protected(item["url"])
            if protected:
                skipped_count += 1
                print(f"   ↳ 관리자 편집본 보존: {item['url']}")
                continue

            if item.get("review_required"):
                upsert_extraction_review(source_id, item)
                review_count += 1
                print(
                    f"   ↳ 추출 품질 검토 표시(본문·원본은 저장): {item['url']} "
                    f"({item.get('review_reason') or 'reason unavailable'})"
                )

            posted_at = _parse_posted_date(item.get("date"))
            refined_data = refine([item])
            if not refined_data:
                dropped_count += 1
                if uses_url_registry:
                    mark_crawl_url_failed(item["url"], "refine returned no result")
                print(f"   ↳ refine 실패로 스킵: {item['url']}")
                if on_progress:
                    on_progress({
                        "event": "notice_status",
                        "source_code": mod.SOURCE_CODE,
                        "url": item["url"],
                        "title": item.get("title"),
                        "status": "failed",
                        "stage": "정제 실패",
                        "error": "refine returned no result",
                    })
                continue

            doc, assets, extra = refined_data[0]
            print(f'제목: {doc.title}')
            print(f'카테고리: {doc.category}')
            print(f'대상: {doc.target}')
            print(f'등록일: {posted_at}')
            print(f'접수 시작일: {doc.start_date}')
            print(f'접수 마감일: {doc.end_date}')
            print(f'url: {doc.url}')
            print(f'요약: {doc.summary}')
            print(f'assets: {len(assets)}건')

            base_body_content = (
                item.get("body_content")
                or doc.content
                or ""
            )

            merged_body_content = base_body_content
            if uses_url_registry:
                mark_crawl_url_stage(item["url"], "refining", "임베딩 생성 중")
            if on_progress:
                on_progress({
                    "event": "notice_status",
                    "source_code": mod.SOURCE_CODE,
                    "url": item["url"],
                    "title": doc.title,
                    "status": "refining",
                    "stage": "임베딩 생성 중",
                })

            chunks = [] if (extra or {}).get('retrieval_mode') == 'curriculum_sql' else embed_document_chunks(
                title=doc.title,
                body_content=(extra or {}).get("document") or merged_body_content,
                attachment_contents=(
                    item.get("attachment_contents")
                    or []
                ),
            )

            embedding_failures = [part.get('error') for chunk in chunks if len(chunk) > 5
                                  for part in chunk[5].get('_search_segments', []) if part.get('error')]
            if embedding_failures:
                if not item.get('review_required'):
                    review_count += 1
                item['review_required'] = True
                item['review_reason'] = '; '.join(filter(None, [item.get('review_reason'),
                    f'검색 입력 {len(embedding_failures)}개 임베딩 실패. 원문·성공 벡터 보존']))
                extra = {**(extra or {}), 'embedding_review': {'failed_inputs':len(embedding_failures)}}
                upsert_extraction_review(source_id, item)

            if uses_url_registry:
                mark_crawl_url_stage(item["url"], "refining", "DB 저장 중")
            if on_progress:
                on_progress({
                    "event": "notice_status",
                    "phase": "saved",
                    "source_code": mod.SOURCE_CODE,
                    "url": item["url"],
                    "title": doc.title,
                    "status": "refining",
                    "stage": "DB 저장 중",
                })

            document_id = insert_document(
                source_id=source_id,
                url=doc.url,
                title=doc.title,
                content=doc.content,
                body_content=item.get("body_content"),
                category=doc.category,
                summary=doc.summary,
                periods=doc.periods,
                audiences=doc.audiences,
                audience=doc.audience,
                extra=extra,
                posted_at=posted_at,
                is_pinned=bool(item.get("is_pinned")),
                apply_registered_notice_history=bool(options.notice_urls),
            )
            insert_assets(document_id, assets)
            if (extra or {}).get('retrieval_mode') != 'curriculum_sql':
                insert_chunks(document_id, chunks)
                has_embedding_changes = True
            if not item.get("review_required"):
                clear_extraction_review(doc.url)
            if uses_url_registry:
                mark_crawl_url_completed(item["url"], posted_at=posted_at)
            from api.asset_workspaces import dispose_working_cache
            dispose_working_cache(item)
            inserted_count += 1
            if on_progress:
                progress_update = {
                    "event": "notice_status",
                    "phase": "saved",
                    "source_code": mod.SOURCE_CODE,
                    "url": item["url"],
                    "title": doc.title,
                    "status": "complete",
                    "stage": "원문 저장 완료 · 일부 검색 입력 임베딩 실패" if embedding_failures else "저장 완료",
                    "embedding_failed_inputs": len(embedding_failures),
                    "document_id": document_id,
                    "current_url": item["url"],
                    "current_title": doc.title,
                }
                progress_update["saved_increment"] = 1
                on_progress(progress_update)

        if manual_collection_scope(mod) == "source" and (inserted_count or skipped_count) and not (dropped_count or review_count):
            # The source page is the registry row, including when saved documents use different URLs.
            mark_crawl_url_completed(mod.config.page_url)

        print(
            f"2. 크롤링/적재 완료: 수집 {crawled_count}개, "
            f"신규 저장 {inserted_count}개, 중복 스킵 {skipped_count}개, "
            f"검토 격리 {review_count}개, refine 드롭 {dropped_count}개"
        )
        crawl_stats = getattr(mod, "last_run_stats", None)
        if crawl_stats:
            print(
                "   ↳ 목록 검증: "
                f"발견 {crawl_stats['discovered']}건, "
                f"기존 확인 {crawl_stats['known']}건, "
                f"상세 성공 {crawl_stats['succeeded']}건, "
                f"상세 실패 {crawl_stats['failed']}건, "
                f"보류 페이지 {crawl_stats['rejected_pages']}개"
            )
        total["crawled"] += crawled_count
        total["inserted"] += inserted_count
        total["skipped"] += skipped_count
        total["dropped"] += dropped_count
        total["review"] += review_count
        if on_progress:
            on_progress({
                "event": "source_status",
                "phase": "source",
                "source_code": mod.SOURCE_CODE,
                "source_name": mod.SOURCE_NAME,
                "status": "complete",
            })

    if total["inserted"] and has_embedding_changes:
        # Keep retained embedding datasets current after the active model has
        # ingested new notices. Failures never affect the active search model.
        from embedding.rebuild import sync_stale_datasets

        try:
            sync_stale_datasets()
        except Exception as exc:
            # Retained copies are optional; active-model ingestion must remain
            # successful even when an inactive provider is unavailable.
            print(f"⚠️ 보관 임베딩 데이터셋 동기화 실패: {exc}")
    return total


if __name__ == "__main__":
    run_ingest()
