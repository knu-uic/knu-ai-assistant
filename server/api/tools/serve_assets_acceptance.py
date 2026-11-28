"""Local UI acceptance API. Only connects to a dedicated knu_asset_test DB."""
import os
from contextlib import asynccontextmanager
from urllib.parse import urlsplit
from fastapi import FastAPI
from fastapi.middleware.cors import CORSMiddleware
from db.pool import pool
from interfaces.http.admin import router as admin_router
from interfaces.http.shared.assets import router as assets_router

if not urlsplit(os.environ.get("DATABASE_URL","")).path.startswith("/knu_asset_test"):
    raise RuntimeError("Acceptance service requires a dedicated knu_asset_test database")

@asynccontextmanager
async def lifespan(app):
    await pool.open()
    try:yield
    finally:await pool.close()

app=FastAPI(lifespan=lifespan)
app.add_middleware(CORSMiddleware,allow_origins=["http://127.0.0.1:15174"],allow_methods=["GET"],allow_headers=["Authorization","Content-Type"])
app.include_router(admin_router,prefix="/api")
app.include_router(assets_router,prefix="/api")
