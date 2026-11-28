import os
from unittest.mock import AsyncMock, patch

import pytest

# Minimum env vars needed so db/schema.py and model.py can be imported
# without a live .env file during unit tests.
os.environ.setdefault("EMBEDDING_DIM", "768")
os.environ.setdefault("DB_PASSWORD", "test")
os.environ.setdefault("DB_USER", "knu-uic")
os.environ.setdefault("DB_NAME", "knu-uic")
os.environ.setdefault("DB_PORT", "5432")
os.environ.setdefault("EMBEDDING_PROVIDER", "local")
os.environ.setdefault("RERANKER_PROVIDER", "local")
os.environ.setdefault("VLM_PROVIDER", "local")
# HS256 권장 최소 키 길이(32바이트) 충족 — 짧으면 pyjwt InsecureKeyLengthWarning
os.environ.setdefault("AUTH_JWT_SECRET", "test-secret-for-unit-tests-0123456789ab")
# 테스트 전용 Fernet 키 (포털 비번 암호화 왕복 테스트용 — 실서비스 키 아님)
os.environ.setdefault("PORTAL_SYNC_ENC_KEY", "07XjrVw_PO7mzB6-G57NPw9swTSf_qlbQA6hVdhyN9k=")


def pytest_configure(config):
    config.addinivalue_line(
        "markers", "real_auth: 인증 우회 없이 실제 토큰 검증을 테스트"
    )
    config.addinivalue_line(
        "markers", "real_rate_limit: 레이트리밋 비활성화 없이 실제 상한 동작을 테스트"
    )


@pytest.fixture(autouse=True)
def isolated_runtime_settings(request, monkeypatch, tmp_path):
    """Unit tests must not read the user's enabled VLM or modify its settings."""
    if request.path.name.endswith("_real.py") or any(m.name.startswith("real_") for m in request.node.iter_markers()):
        return
    monkeypatch.setenv("KNU_MANAGER_SETTINGS_PATH", str(tmp_path / "unit-settings.json"))
    import model
    monkeypatch.setattr(model, "_LOCAL_INFERENCE_LOCK_PATH", tmp_path / "unit-inference.lock")


@pytest.fixture(autouse=True)
def isolated_page_layout(request, monkeypatch):
    """Unit tests do not download or load the detector; real audits use it."""
    if request.path.name.endswith("_real.py") or any(m.name.startswith("real_") for m in request.node.iter_markers()):
        return
    from extractors import page_layout
    monkeypatch.setattr(page_layout, "detect", lambda _image: {"model": page_layout.MODEL,
        "version": page_layout.VERSION, "regions": []})


@pytest.fixture(autouse=True)
def in_memory_auth_sessions(monkeypatch):
    """Keep revocable portal-session tests independent from a live Redis server."""
    from api import deps

    active = {}

    def create(principal):
        session_id = f"test-session-{len(active) + 1}"
        active[session_id] = principal
        return session_id

    def is_active(session_id, principal):
        return active.get(session_id) == principal

    def revoke(session_id, principal):
        if not is_active(session_id, principal):
            return False
        del active[session_id]
        return True

    monkeypatch.setattr(deps, "create_auth_session", create)
    monkeypatch.setattr(deps, "is_auth_session_active", is_active)
    monkeypatch.setattr(deps, "revoke_auth_session", revoke)
    return active


@pytest.fixture(autouse=True)
def bypass_auth(request):
    """보호 라우터 테스트가 토큰 없이 동작하도록 require_user를 대체.
    실제 인증 동작을 검증하는 테스트는 @pytest.mark.real_auth로 우회를 끈다."""
    if "real_auth" in request.keywords:
        yield
        return
    from api.main import app
    from api.deps import optional_user, require_user

    app.dependency_overrides[require_user] = lambda: "testuser"
    app.dependency_overrides[optional_user] = lambda: "testuser"
    yield
    app.dependency_overrides.pop(require_user, None)
    app.dependency_overrides.pop(optional_user, None)


@pytest.fixture(autouse=True)
def disable_rate_limit(request):
    """일반 테스트가 호출 누적으로 429에 걸리지 않도록 limiter를 끈다.
    실제 상한 동작 테스트는 @pytest.mark.real_rate_limit으로 켜고, 카운터를 초기화한다."""
    from api.ratelimit import limiter

    if "real_rate_limit" in request.keywords:
        limiter.reset()
        yield
        limiter.reset()
        return
    # MCP uses the same storage directly, outside SlowAPI's enabled switch.
    # Keep separate tests from sharing its principal counter as well.
    limiter.reset()
    limiter.enabled = False
    yield
    limiter.enabled = True


@pytest.fixture(autouse=True)
def mock_pool_lifecycle():
    """AsyncConnectionPool은 open/close 후 재사용 불가.
    테스트마다 lifespan이 pool.open/close를 호출하므로 noop으로 대체한다."""
    from db.pool import pool
    with patch.object(pool, "open", AsyncMock()), \
         patch.object(pool, "close", AsyncMock()):
        yield
