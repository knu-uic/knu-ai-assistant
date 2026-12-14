"""Compose the HTTP interfaces without changing their public URL contract."""

from fastapi import Depends, FastAPI

from api.deps import require_user
from interfaces.http.codmes import plugin_data
from interfaces.http.shared import assets, auth, health, me, notices, document_data, university_life
from interfaces.http.client import academic, chat, conversations, counseling, llm_accounts, lms, portal, search
from interfaces.http import admin, document_model


def register_http_routes(app: FastAPI) -> None:
    """Attach shared, KNU client (web/mobile), and Codmes Surface HTTP adapters.

    The grouping here is architectural ownership, not a URL namespace.
    Existing `/api/*` paths remain stable for all consumers.
    """

    # Shared contracts used by KNU web/mobile and the Codmes Surface.
    app.include_router(health.router, prefix="/api")
    app.include_router(auth.router, prefix="/api")
    app.include_router(notices.router, prefix="/api")
    app.include_router(university_life.router, prefix="/api")
    app.include_router(assets.router, prefix="/api")
    app.include_router(document_data.router, prefix="/api")
    app.include_router(me.router, prefix="/api", dependencies=[Depends(require_user)])

    # KNU client contracts shared by the web and mobile applications.
    app.include_router(academic.router, prefix="/api")
    app.include_router(chat.router, prefix="/api", dependencies=[Depends(require_user)])
    app.include_router(counseling.router, prefix="/api", dependencies=[Depends(require_user)])
    app.include_router(conversations.router, prefix="/api", dependencies=[Depends(require_user)])
    app.include_router(llm_accounts.router, prefix="/api", dependencies=[Depends(require_user)])
    app.include_router(search.router, prefix="/api", dependencies=[Depends(require_user)])
    app.include_router(portal.router, prefix="/api", dependencies=[Depends(require_user)])
    app.include_router(lms.router, prefix="/api", dependencies=[Depends(require_user)])

    # Codmes-native Surface data adapters.
    app.include_router(plugin_data.router, prefix="/api")

    # 별도 KNU Server Manager에서만 사용하는 로컬 관리자 계약.
    app.include_router(admin.router, prefix="/api")
    app.include_router(document_model.router, prefix="/api")
