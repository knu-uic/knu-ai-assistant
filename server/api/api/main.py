from contextlib import asynccontextmanager
import os

import anyio
from fastapi import FastAPI, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse
from slowapi.errors import RateLimitExceeded

from interfaces.http.gateway import GatewayMiddleware
from config import WEB_CORS_ORIGINS
from db.pool import pool
from api.ratelimit import limiter
from api.runtime_settings import load_settings, save_settings, settings_path
from embedding import managed_model
from retrieval.private_ai_core import supervise
from interfaces.http.routes import register_http_routes
from interfaces.mcp import create_mcp_app, mcp_asgi_app


async def _prepare_managed_embedding() -> None:
    if not managed_model.supported():
        return
    settings = load_settings()
    if os.getenv("KNU_MANAGED_EMBEDDING_DEFAULT") == "1" and not settings_path().exists():
        async with pool.connection() as conn:
            cursor = await conn.execute("SELECT EXISTS (SELECT 1 FROM content)")
            has_content = (await cursor.fetchone())[0]
        # Keep even the implicit Ollama profile of a database from an older app.
        if not has_content and not settings_path().exists():
            settings["embedding"].update(
                provider=managed_model.PROVIDER, model=managed_model.MODEL,
                dimension=managed_model.DIMENSION, base_url="", api_key="",
            )
            save_settings(settings)
    if (os.getenv("KNU_MANAGED_EMBEDDING_ON_DEMAND") != "1"
            and load_settings()["embedding"]["provider"] == managed_model.PROVIDER):
        await anyio.to_thread.run_sync(managed_model.start_download)


@asynccontextmanager
async def lifespan(app: FastAPI):
    from api.academic_events import AcademicEvents

    app.state.academic_events = AcademicEvents()
    await pool.open()
    engine = supervise()
    await anyio.to_thread.run_sync(engine.__enter__)
    try:
        await _prepare_managed_embedding()
        mcp_app = create_mcp_app()
        mcp_asgi_app.app = mcp_app
        async with mcp_app.router.lifespan_context(mcp_app):
            yield
    finally:
        await app.state.academic_events.close()
        from api import document_model
        document_model.unload()
        mcp_asgi_app.app = None
        await anyio.to_thread.run_sync(engine.__exit__, None, None, None)
        await pool.close()


app = FastAPI(title="KNU AI Assistant API", lifespan=lifespan)
app.state.limiter = limiter
app.add_middleware(GatewayMiddleware)

# 웹 SPA 오리진 허용. 개발은 vite proxy로 동일 오리진이라 불필요하나,
# prod에서 웹이 API를 다른 오리진으로 직접 호출하는 경우 대비.
if WEB_CORS_ORIGINS:
    app.add_middleware(
        CORSMiddleware,
        allow_origins=WEB_CORS_ORIGINS,
        allow_credentials=True,
        allow_methods=["*"],
        allow_headers=["*"],
    )


@app.exception_handler(RateLimitExceeded)
async def rate_limit_handler(request: Request, exc: RateLimitExceeded) -> JSONResponse:
    # dart _handleError는 top-level detail 문자열을 그대로 노출 → 유저용 한국어로.
    return JSONResponse(
        status_code=429,
        content={"detail": "요청이 너무 많습니다. 잠시 후 다시 시도해주세요."},
    )


register_http_routes(app)
app.mount("/api/mcp", mcp_asgi_app)
