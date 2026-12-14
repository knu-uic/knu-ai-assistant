import pytest

@pytest.fixture(autouse=True)
def isolate_editorial_reads(monkeypatch):
    # These pipeline unit tests stub storage; editorial protection has separate database tests.
    monkeypatch.setattr("db.documents.is_editorial_protected", lambda url: False)

def test_time_based_archive_still_runs_when_crawl_returns_no_items(monkeypatch):
    import pipelines.ingest as ingest

    class FailedCrawler:
        SOURCE_CODE = "failed"
        SOURCE_NAME = "실패 게시판"
        KIND = "notice"
        DEPARTMENT = "공통"
        BASE_URL = "https://example.test"
        last_run_stats = {
            "discovered": 16,
            "known": 0,
            "succeeded": 0,
            "failed": 16,
            "accepted_pages": 0,
            "rejected_pages": 1,
        }

        def collect_pinned_urls(self):
            return set()

        def crawling(self, should_skip=None):
            return iter(())

    archived = []
    monkeypatch.setattr(ingest, "CRAWLERS", [FailedCrawler()])
    monkeypatch.setattr(ingest, "init_db", lambda: None)
    monkeypatch.setattr(ingest, "sync_pinned_urls", lambda urls: None)
    monkeypatch.setattr(
        ingest,
        "archive_documents",
        lambda protected_urls: archived.append(protected_urls),
    )
    monkeypatch.setattr(ingest, "upsert_source", lambda **kwargs: 1)

    result = ingest.run_ingest()

    assert archived == [set()]
    assert result == {
        "crawled": 0,
        "inserted": 0,
        "skipped": 0,
        "dropped": 0,
        "review": 0,
    }


@pytest.mark.parametrize("embedding_failed", [False, True])
def test_review_required_item_keeps_notice_and_original_assets_but_marks_review(monkeypatch, embedding_failed):
    import pipelines.ingest as ingest

    item = {
        "url": "https://example.test/review",
        "title": "검토 필요 HWP",
        "review_required": True,
        "review_reason": "hwp_cross_validation_below_threshold",
        "extraction_quality": [{"score": 0.7}],
        "body_content": "공지 본문",
        "assets": [{"kind": "attachment_hwp", "source_url": "https://example.test/a.hwp"}],
    }

    class ReviewCrawler:
        SOURCE_CODE = "review"
        SOURCE_NAME = "검토 게시판"
        KIND = "notice"
        DEPARTMENT = "공통"
        BASE_URL = "https://example.test"

        def collect_pinned_urls(self):
            return set()

        def crawling(self, should_skip=None):
            yield item

    reviewed = []
    monkeypatch.setattr(ingest, "CRAWLERS", [ReviewCrawler()])
    monkeypatch.setattr(ingest, "init_db", lambda: None)
    monkeypatch.setattr(ingest, "sync_pinned_urls", lambda urls: None)
    monkeypatch.setattr(ingest, "archive_documents", lambda **kwargs: 0)
    monkeypatch.setattr(ingest, "upsert_source", lambda **kwargs: 9)
    monkeypatch.setattr(ingest, "document_is_current", lambda url: False)
    monkeypatch.setattr(
        ingest,
        "upsert_extraction_review",
        lambda source_id, value: reviewed.append((source_id, value)),
    )
    class Doc:
        title = "검토 필요 HWP"
        content = "공지 본문"
        url = item["url"]
        category = "일반(기타)"
        target = None
        start_date = None
        end_date = None
        keywords = []
        summary = "요약"
        topics = []
        series_key = None
        periods = []
        audiences = []
        audience = None
        application = None
        extraction_confidence = 0.5

    inserted_assets = []
    monkeypatch.setattr(ingest, "refine", lambda values: [(Doc(), item["assets"], None)])
    monkeypatch.setattr(ingest, "insert_document", lambda **kwargs: 77)
    monkeypatch.setattr(ingest, "insert_assets", lambda notice_id, assets: inserted_assets.extend(assets))
    monkeypatch.setattr(ingest, "insert_chunks", lambda *args: None)
    monkeypatch.setattr(ingest, "embed_document_chunks", lambda **kwargs: [(0,"original table",None,"attachment","table.xlsx",{"_search_segments":[{"error":"context limit exceeded"}]})] if embedding_failed else [])
    monkeypatch.setattr(ingest, "clear_extraction_review", lambda url: (_ for _ in ()).throw(AssertionError("review must remain")))

    result = ingest.run_ingest()

    assert reviewed == [(9, item)] * (2 if embedding_failed else 1)
    assert result["review"] == 1
    assert result["inserted"] == 1
    assert inserted_assets == item["assets"]


def test_paged_notice_is_checkpointed_before_llm_refinement(monkeypatch):
    import embedding.rebuild as rebuild
    import pipelines.ingest as ingest

    item = {
        "url": "https://example.test/immediate",
        "title": "즉시 저장 공지",
        "content": "본문",
        "body_content": "본문",
        "date": "2026-09-16",
        "assets": [{"kind": "attachment", "source_url": "https://example.test/a.pdf"}],
        "_crawl_page": 1,
    }

    class PagedCrawler:
        SOURCE_CODE = "paged"
        SOURCE_NAME = "페이지 공지"
        KIND = "notice"
        DEPARTMENT = "공통"
        BASE_URL = "https://example.test"

        def detect_total_pages(self):
            return 1

        def collect_pinned_urls(self):
            return set()

        def crawling(self, **kwargs):
            kwargs["on_detail_ready"](item)
            assert checkpoints == [(5, item)]
            yield item

    class Doc:
        title = item["title"]
        content = item["content"]
        url = item["url"]
        category = "일반(기타)"
        target = None
        start_date = None
        end_date = None
        keywords = []
        summary = "요약"
        topics = []
        series_key = None
        periods = []
        audiences = []
        audience = None
        application = None
        extraction_confidence = 0.9

    inserts = []
    asset_writes = []
    checkpoints = []
    stages = []
    progress = []
    monkeypatch.setattr(ingest, "CRAWLERS", [PagedCrawler()])
    monkeypatch.setattr(ingest, "init_db", lambda: None)
    monkeypatch.setattr(ingest, "sync_pinned_urls", lambda _urls: None)
    monkeypatch.setattr(ingest, "archive_documents", lambda **_kwargs: 0)
    monkeypatch.setattr(ingest, "upsert_source", lambda **_kwargs: 5)
    monkeypatch.setattr(ingest, "select_crawl_records", lambda _sid, records, **_kwargs: records)
    monkeypatch.setattr(ingest, "load_crawl_checkpoints", lambda _sid: [])
    monkeypatch.setattr(ingest, "load_crawl_detail_checkpoints", lambda _sid: {})
    monkeypatch.setattr(ingest, "save_crawl_attachment_checkpoint", lambda *_args: None)
    monkeypatch.setattr(
        ingest,
        "save_crawl_checkpoint",
        lambda source_id, value: checkpoints.append((source_id, value)),
    )
    monkeypatch.setattr(
        ingest,
        "mark_crawl_url_stage",
        lambda url, status, stage: stages.append((url, status, stage)),
    )
    monkeypatch.setattr(ingest, "insert_document", lambda **kwargs: inserts.append(kwargs) or 41)
    monkeypatch.setattr(ingest, "insert_assets", lambda notice_id, assets: asset_writes.append((notice_id, assets)))
    monkeypatch.setattr(ingest, "refine", lambda _values: [(Doc(), item["assets"], None)])
    monkeypatch.setattr(ingest, "embed_document_chunks", lambda **_kwargs: [])
    monkeypatch.setattr(ingest, "insert_chunks", lambda *_args: None)
    monkeypatch.setattr(ingest, "mark_crawl_url_completed", lambda *_args, **_kwargs: None)
    monkeypatch.setattr(ingest, "clear_extraction_review", lambda _url: None)
    monkeypatch.setattr(rebuild, "sync_stale_datasets", lambda: None)

    result = ingest.run_ingest(on_progress=progress.append)

    assert len(inserts) == 1
    assert checkpoints == [(5, item)]
    assert stages == [
        (item["url"], "refining", "LLM 정제 중 · 카테고리·대상·일정·요약 분석"),
        (item["url"], "refining", "임베딩 생성 중"),
        (item["url"], "refining", "DB 저장 중"),
    ]
    assert asset_writes == [(41, item["assets"])]
    assert [event["status"] for event in progress if event.get("url") == item["url"]] == [
        "ready", "refining", "refining", "refining", "complete",
    ]
    assert sum(event.get("saved_increment", 0) for event in progress) == 1
    assert result["inserted"] == 1


def test_paged_notice_resumes_from_checkpoint_without_downloading_again(monkeypatch):
    import embedding.rebuild as rebuild
    import pipelines.ingest as ingest

    item = {
        "url": "https://example.test/resume",
        "title": "중단 후 재개 공지",
        "content": "본문",
        "body_content": "본문",
        "date": "2026-09-16",
        "assets": [{"kind": "attachment", "source_url": "https://example.test/a.pdf"}],
        "_crawl_page": 1,
    }

    class PagedCrawler:
        SOURCE_CODE = "paged"
        SOURCE_NAME = "페이지 공지"
        KIND = "notice"
        DEPARTMENT = "공통"
        BASE_URL = "https://example.test"

        def detect_total_pages(self):
            return 1

        def collect_pinned_urls(self):
            return set()

        def crawling(self, **_kwargs):
            return iter(())

    class Doc:
        title = item["title"]
        content = item["content"]
        url = item["url"]
        category = "일반(기타)"
        target = None
        start_date = None
        end_date = None
        keywords = []
        summary = "요약"
        topics = []
        series_key = None
        periods = []
        audiences = []
        audience = None
        application = None
        extraction_confidence = 0.9

    completed = []
    monkeypatch.setattr(ingest, "CRAWLERS", [PagedCrawler()])
    monkeypatch.setattr(ingest, "init_db", lambda: None)
    monkeypatch.setattr(ingest, "sync_pinned_urls", lambda _urls: None)
    monkeypatch.setattr(ingest, "archive_documents", lambda **_kwargs: 0)
    monkeypatch.setattr(ingest, "upsert_source", lambda **_kwargs: 5)
    monkeypatch.setattr(ingest, "load_crawl_checkpoints", lambda _sid: [item])
    monkeypatch.setattr(ingest, "load_crawl_detail_checkpoints", lambda _sid: {})
    monkeypatch.setattr(ingest, "save_crawl_attachment_checkpoint", lambda *_args: None)
    monkeypatch.setattr(ingest, "mark_crawl_url_stage", lambda *_args: None)
    monkeypatch.setattr(ingest, "refine", lambda _values: [(Doc(), item["assets"], None)])
    monkeypatch.setattr(ingest, "embed_document_chunks", lambda **_kwargs: [])
    monkeypatch.setattr(ingest, "insert_document", lambda **_kwargs: 42)
    monkeypatch.setattr(ingest, "insert_assets", lambda *_args: None)
    monkeypatch.setattr(ingest, "insert_chunks", lambda *_args: None)
    monkeypatch.setattr(
        ingest,
        "mark_crawl_url_completed",
        lambda url, **_kwargs: completed.append(url),
    )
    monkeypatch.setattr(ingest, "clear_extraction_review", lambda _url: None)
    monkeypatch.setattr(rebuild, "sync_stale_datasets", lambda: None)

    result = ingest.run_ingest()

    assert result["inserted"] == 1
    assert completed == [item["url"]]
def test_document_resume_reads_stable_url_without_requiring_old_list_page(monkeypatch):
    from pipelines import ingest
    from unittest.mock import Mock
    url = "https://example.test/old-notice"
    item = {"url": url, "title": "Ready attachment"}
    crawler = Mock()
    crawler.crawl_detail.return_value = item
    saved = []
    monkeypatch.setattr("db.document_jobs.resume_notice", lambda url: None)
    monkeypatch.setattr(ingest, "mark_crawl_url_stage", lambda *args: None)
    checkpoints = {url: {"kind": "detail", "attachments": {}}}
    result = list(ingest._resume_detail_urls(crawler, [url, "https://other.test"], checkpoints, saved.append,
                                            registered={url: {"is_pinned": True}}))
    assert result == saved == [item]
    crawler.crawling.assert_not_called()
    assert crawler.crawl_detail.call_args.args == (url,)
    assert crawler.crawl_detail.call_args.kwargs["detail_checkpoint"] == checkpoints[url]
    assert crawler.crawl_detail.call_args.kwargs["is_pinned"]
    assert ingest.CrawlOptions.from_value({"notice_urls": [url]}).notice_urls == (url,)
