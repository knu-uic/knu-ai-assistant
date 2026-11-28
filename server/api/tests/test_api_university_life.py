from fastapi.testclient import TestClient
from api.main import app
import interfaces.http.shared.university_life as routes


SOURCES = [
    {"code": "a", "name": "컴퓨터공학과 교과과정표", "department": "컴퓨터공학과", "academic_type": "curriculum"},
    {"code": "b", "name": "장학안내", "department": "공통", "academic_type": "guide"},
]


def test_curriculum_groups_years_without_truncating_or_mixing_guides(monkeypatch):
    calls = []
    monkeypatch.setattr(routes, "academic_sources", lambda kind=None: [s for s in SOURCES if kind is None or s["academic_type"] == kind])
    monkeypatch.setattr(routes, "list_documents", lambda codes, department: calls.append((codes, department)) or [
        {"content_id": year, "source_code": "a", "title": f"{year} 입학자", "url": f"https://school/{year}", "year_label": f"{year}학년도 입학자 적용"}
        for year in range(2026, 2013, -1)])
    with TestClient(app) as client:
        response = client.get("/api/university-life?document_type=curriculum&department=컴퓨터공학과")
    assert response.status_code == 200
    data = response.json()
    assert calls == [(["a"], "컴퓨터공학과")]
    assert data["departments"] == ["컴퓨터공학과"]
    assert len(data["groups"]) == 1
    assert data["groups"][0]["title"] == SOURCES[0]["name"]
    assert [d["content_id"] for d in data["groups"][0]["documents"]] == list(range(2026, 2013, -1))


def test_guides_remain_individual_documents_and_unknown_sources_are_ignored(monkeypatch):
    monkeypatch.setattr(routes, "academic_sources", lambda kind=None: [SOURCES[1]])
    captured = []
    def rows(codes, department):
        captured.append(codes)
        return [{"content_id": i, "source_code": code, "title": f"안내{i}", "url": "https://school"}
                for i, code in [(1, "b"), (2, "b"), (3, "unknown")]]
    monkeypatch.setattr(routes, "list_documents", rows)
    with TestClient(app) as client:
        response = client.get("/api/university-life?document_type=guide")
        invalid = client.get("/api/university-life?document_type=notice")
    assert response.status_code == 200
    assert captured == [["b"]]
    assert [g["title"] for g in response.json()["groups"]] == ["안내1", "안내2"]
    assert invalid.status_code == 422


def test_detail_is_student_safe_and_missing_or_notice_ids_are_not_exposed(monkeypatch):
    captured = []
    def read(content_id, codes):
        captured.append((content_id, codes))
        if content_id != 10:
            return None
        return {"content_id": 10, "title": "안내", "url": "https://school", "original_url": "https://school",
                "html": "<table><tr><td>본문</td></tr></table>", "text": "본문", "attachments": [],
                "storage_path": "/private/data", "admin_extra": "internal"}
    monkeypatch.setattr(routes, "academic_sources", lambda: SOURCES)
    monkeypatch.setattr(routes, "read_document", read)
    with TestClient(app) as client:
        found = client.get("/api/university-life/10")
        missing = client.get("/api/university-life/11")
    assert found.status_code == 200
    assert found.json()["html"].startswith("<table>")
    assert "storage_path" not in found.json() and "admin_extra" not in found.json()
    assert missing.status_code == 404
    assert captured == [(10, ["a", "b"]), (11, ["a", "b"])]


def test_curriculum_returns_original_page_without_reading_or_rendering_extracted_tables(monkeypatch):
    from unittest.mock import MagicMock
    from db import university_life as database
    import db.documents
    import crawlers.registry
    monkeypatch.setattr(crawlers.registry, 'academic_sources', lambda kind: [{'code': 'cse'}])
    monkeypatch.setattr(db.documents, 'get_stored_document', lambda **kw: (_ for _ in ()).throw(AssertionError('must not parse curriculum')))
    cursor = MagicMock()
    cursor.execute.return_value.fetchone.side_effect = [
        {'content_id': 39, 'title': '2021~2024', 'url': 'https://school/year', 'source_id': 3, 'code': 'cse',
         'extra': {'source_pdf_url': 'https://school/pdf', 'source_sha256': 'a' * 64, 'curriculum': {'page_number': 5}}},
        {'asset_id': 435},
    ]
    pool = MagicMock()
    pool.connection.return_value.__enter__.return_value.cursor.return_value.__enter__.return_value = cursor
    monkeypatch.setattr(database, 'sync_pool', pool)
    result = database.read_document(39, ['cse'])
    assert result['document_type'] == 'curriculum'
    assert result['page_image_url'] == '/api/notice-attachments/435/pages/5/image'
    assert result['html'] == result['text'] == ''
    query, params = cursor.execute.call_args_list[1].args
    assert 'b.sha256=%s' in query
    assert params == (3, 'https://school/pdf', 'a' * 64)
