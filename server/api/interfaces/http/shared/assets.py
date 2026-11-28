"""Public images extracted from already-public university notices."""
from fastapi import APIRouter
from fastapi.responses import Response
from fastapi import HTTPException
import anyio
from urllib.parse import quote
from db.assets import read_asset

from db.pool import pool

router = APIRouter()


@router.get("/notice-assets/{asset_id}/content")
async def notice_asset_content(asset_id: int) -> Response:
    async with pool.connection() as conn:
        allowed = await (await conn.execute("SELECT 1 FROM content_asset a JOIN published_content n USING(content_id) WHERE a.asset_id=%s", (asset_id,))).fetchone()
        if not allowed: raise HTTPException(404,"공개된 그림이 없습니다.")
        raw,mime,_name = await read_asset(conn,asset_id,images_only=True)
    return Response(raw,media_type=mime,headers={"Content-Disposition":"inline", "X-Content-Type-Options":"nosniff"})


@router.get("/notice-attachments/{asset_id}/content")
async def notice_attachment_content(asset_id: int) -> Response:
    from db.attachment_sources import load_attachment
    try:
        source = await anyio.to_thread.run_sync(load_attachment, asset_id)
    except ValueError as error:
        raise HTTPException(404, str(error)) from error
    return Response(source["data"], media_type=source["mime_type"] or "application/octet-stream",
                    headers={"Content-Disposition": "attachment; filename*=UTF-8''" + quote(source["filename"] or "attachment", safe=""),
                             "X-Content-Type-Options": "nosniff"})


@router.get("/notice-attachments/{asset_id}/pages/{page}/image")
async def notice_attachment_page(asset_id: int, page: int) -> Response:
    from db.attachment_sources import load_attachment
    from extractors.attachment_pages import read_pages, PaginationUnavailable
    def render():
        source = load_attachment(asset_id)
        pages, _ = read_pages(source["data"], source["filename"], page, document=source["document"], view_data=source.get("view_data"))
        return pages[0]["image"]
    try:
        image = await anyio.to_thread.run_sync(render)
    except PaginationUnavailable as error:
        raise HTTPException(422, str(error)) from error
    except ValueError as error:
        raise HTTPException(404, str(error)) from error
    return Response(image, media_type="image/png", headers={"X-Content-Type-Options": "nosniff"})
