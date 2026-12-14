"""Authenticated controls for the lazy MinerU Pro document model."""
from fastapi import APIRouter, Depends, HTTPException
from pydantic import BaseModel, StrictBool
from api import document_model, mineru_download
from api.runtime_settings import update_settings_section
from interfaces.http.admin import require_admin

router = APIRouter(dependencies=[Depends(require_admin)])


@router.get("/admin/settings/document-model")
def status():
    return document_model.status()


class DocumentModelSettings(BaseModel):
    enabled: StrictBool


@router.put("/admin/settings/document-model")
def update(req: DocumentModelSettings):
    update_settings_section('document_analysis', {'enabled': req.enabled})
    # A page already in flight finishes normally and frees its model memory.
    # New calls (including workers waiting for the inference slot) check enabled.
    return document_model.status()


@router.post("/admin/settings/document-model/unload")
def unload():
    document_model.unload()
    return document_model.status()


@router.post("/admin/settings/document-model/download")
def start_download():
    try:
        mineru_download.start_download()
    except ValueError as error:
        raise HTTPException(422, str(error)) from error
    return document_model.status()
