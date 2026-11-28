"""Authenticated data transport for host document tools, not an MCP tool gateway."""
import base64
import anyio
from fastapi import APIRouter,Depends,HTTPException,Request
from api.deps import require_user
from api.document_service import DOCUMENT_SERVICE
from api.document_source_links import source_links
from api.ratelimit import allow_rate_limited_request
from config import RATE_LIMIT_MCP
from interfaces.http.schemas.document_data import ReadRequest,PagesRequest,ImageRequest,CropRequest,SpreadsheetRequest
from common_tools.spreadsheet_contracts import ExcelQueryArguments


async def authenticated_reader(request:Request,principal:str=Depends(require_user)):
    if not allow_rate_limited_request('document-data:'+principal,RATE_LIMIT_MCP):
        raise HTTPException(429,'문서 조회 요청이 너무 많습니다.')
    return principal


router=APIRouter(prefix='/document-data',tags=['document-data'],dependencies=[Depends(authenticated_reader)])


def pixels(payload,images):
    return {**source_links(payload),'images':[{'mime_type':'image/png','data_base64':base64.b64encode(raw).decode()} for raw in images]}


async def run(operation,*args):
    try:
        return await anyio.to_thread.run_sync(operation,*args)
    except ValueError as error:
        raise HTTPException(422,str(error)) from error


@router.post('/read')
async def read(body:ReadRequest):
    try:
        return source_links(await DOCUMENT_SERVICE.read(**body.model_dump()))
    except ValueError as error:
        raise HTTPException(422,str(error)) from error


@router.post('/pages')
async def pages(body:PagesRequest):
    payload,images=await run(DOCUMENT_SERVICE.pages,body.file_ref,body.page_start,body.page_end)
    return pixels(payload,images)


@router.post('/image')
async def image(body:ImageRequest):
    payload,images=await run(DOCUMENT_SERVICE.image,body.image_ref)
    return pixels(payload,images)


@router.post('/crop')
async def crop(body:CropRequest):
    payload,images=await run(DOCUMENT_SERVICE.crop,body.file_ref,body.page_number,body.page_image_sha256,body.bbox)
    return pixels(payload,images)


@router.post('/spreadsheet')
async def spreadsheet(body:SpreadsheetRequest):
    args=ExcelQueryArguments.model_validate(body.model_dump(exclude={'file_ref'}))
    return source_links(await run(DOCUMENT_SERVICE.spreadsheet,body.file_ref,args))
