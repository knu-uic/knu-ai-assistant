"""Document tool definitions and execution for the KNU PICK harness."""
import base64,json
from typing import Annotated,Literal
import anyio
from pydantic import Field
from fastmcp.tools.tool import FunctionTool, ToolResult
from mcp.types import ImageContent, TextContent, ToolAnnotations
from api.document_service import DOCUMENT_SERVICE
from api.document_source_links import source_links
from common_tools.contracts import DETAIL_DESCRIPTION
from common_tools.spreadsheet_contracts import ExcelQueryArguments,ExcelFilter,Column


def result(payload,images=()):
    payload=source_links(payload)
    return ToolResult(content=[TextContent(type='text',text=json.dumps(payload,ensure_ascii=False)),*[ImageContent(type='image',mimeType='image/png',data=base64.b64encode(raw).decode()) for raw in images]],structured_content=payload)


def document_tools(service):
    async def documents_read(
        source_ref: Annotated[str|None,Field(max_length=256,description='Copy source_ref for a page or block, table_ref for matched rows, or original_table_ref for the whole table. Use alone for initial read.')]=None,
        document_ref: Annotated[str|None,Field(description='Exact document_ref for an explicitly selected scope. Use source_ref when the search hit already locates it.')]=None,
        file_ref: Annotated[str|None,Field(description='Exact file_ref. Use with page_start to read from that location directly, or with scope=attachment to read the entire file.')]=None,
        page_start: Annotated[int|None,Field(ge=1,description='First original page or PPT slide. Requires file_ref. Use retrieved locations, not guessed numbers.')]=None,
        page_end: Annotated[int|None,Field(ge=1,description='Inclusive final page/slide. Omitted reads page_start only.')]=None,
        max_chars: Annotated[int|None,Field(ge=1000,le=120000)]=None,
        start_block: Annotated[int,Field(ge=1,description='Block within selected scope; continue using exact next_arguments.')]=1,
        end_block: Annotated[int|None,Field(ge=1)]=None,
        start_row: Annotated[int|None,Field(ge=1,description='1-based original row within start_block table. Omit initially; follow next_arguments for automatic row paging.')]=None,
        end_row: Annotated[int|None,Field(ge=1,description='Inclusive original table row; restricts this read to start_block.')]=None,
        scope: Annotated[Literal['body','attachments','document','attachment']|None,Field(description='body reads notice text, attachments lists files, document reads the entire document, and attachment reads the selected file. Explicitly select the whole scope when planning a full review.')]=None,
        source_hash: Annotated[str|None,Field(pattern=r'^[0-9a-f]{64}$',description='Continuation only: omit initially; use the previous read source_hash, never file/image hash or block ID.')]=None,
    )->dict:
        return source_links(await service.read(document_ref,source_ref=source_ref,file_ref=file_ref,page_start=page_start,page_end=page_end,max_chars=max_chars,start_block=start_block,end_block=end_block,scope=scope,source_hash=source_hash,start_row=start_row,end_row=end_row))

    read_tool = FunctionTool.from_function(documents_read, description=DETAIL_DESCRIPTION)
    read_tool.parameters['anyOf'] = [
        {'required': ['source_ref'], 'properties': {'source_ref': {'type': 'string'}}},
        {'required': ['document_ref'], 'properties': {'document_ref': {'type': 'string'}}},
        {'required': ['file_ref', 'page_start'], 'properties': {'file_ref': {'type': 'string'}, 'page_start': {'type': 'integer'}}},
        {'required': ['file_ref', 'scope'], 'properties': {'file_ref': {'type': 'string'}, 'scope': {'const': 'attachment'}}},
    ]

    @FunctionTool.from_function
    async def spreadsheets_query(
        file_ref: Annotated[str, Field(description='Provider-qualified file_ref returned by search or document detail.')],
        action: Literal['inspect', 'rows', 'aggregate'] = 'inspect',
        sheet: Annotated[str | None, Field(description='Exact sheet name returned by inspect.')] = None,
        preview_start: Annotated[int, Field(ge=1, description='Starting original row for the inspect preview.')] = 1,
        header_start: Annotated[int | None, Field(ge=1, description='Header starting source row confirmed in inspect. Required for rows/aggregate.')] = None,
        header_end: Annotated[int | None, Field(ge=1)] = None,
        data_start: Annotated[int | None, Field(ge=1, description='Default: the row after the header.')] = None,
        data_end: Annotated[int | None, Field(ge=1, description='Default: the sheet last row. Specify to exclude totals or notes.')] = None,
        filters: Annotated[list[ExcelFilter], Field(max_length=10, description='AND across filters. Columns use A/B/... IDs from inspect.')] = [],
        function: Literal['count', 'sum', 'mean', 'min', 'max'] | None = None,
        column: Column | None = None,
        first_last_column: Column | None = None,
        offset: Annotated[int, Field(ge=0)] = 0,
        limit: Annotated[int, Field(ge=1, le=50)] = 20,
    ) -> dict:
        'Query original XLS/XLSX cells. inspect returns sheets, column IDs and header previews. rows reads matching source rows; aggregate calculates over the full selected original-cell range, never retrieved chunks. Filters are AND. count counts nonempty matching rows; sum/mean/min/max require column. first_last_column returns original-order endpoint values.'
        args = ExcelQueryArguments.model_validate({key: value for key, value in locals().items() if key in ExcelQueryArguments.model_fields})
        return source_links(await anyio.to_thread.run_sync(service.spreadsheet,file_ref,args))

    @FunctionTool.from_function
    async def documents_get_pages(
        file_ref: Annotated[str,Field(description='Exact provider-qualified file_ref returned by search/detail.')],
        page_start: Annotated[int,Field(ge=1,description='1-based original PDF page, PPT slide, stored Word/Excel print page, or computed HWP page.')],
        page_end: Annotated[int|None,Field(ge=1,description='Inclusive end; at most four pages per call.')]=None,
    )->ToolResult:
        """View original page pixels for a requested image, diagram, or visual layout, or when stored text is unavailable and visual evidence can resolve a fact. Use documents_read for original text and tables. Verify the page location first. HWP uses computed pages; Word/Excel use stored print pages."""
        from extractors.attachment_pages import PaginationUnavailable
        try:
            payload,images=await anyio.to_thread.run_sync(service.pages,file_ref,page_start,page_end)
        except (PaginationUnavailable,ValueError) as error:
            return result({'status':'unavailable','file_ref':file_ref,'reason':str(error)})
        return result(payload,images)

    @FunctionTool.from_function
    async def images_read(image_ref: Annotated[str,Field(description='Exact provider-qualified image_ref in retrieved related_images.')])->ToolResult:
        """View actual pixels of an available extracted image. There are no ingestion-time semantic explanations."""
        payload,images=await anyio.to_thread.run_sync(service.image,image_ref)
        return result(payload,images)

    @FunctionTool.from_function
    async def images_crop_page(
        file_ref: Annotated[str,Field(description='Exact file_ref of the previously viewed page.')],
        page_number: Annotated[int,Field(ge=1)],
        page_image_sha256: Annotated[str,Field(pattern='^[a-f0-9]{64}$',description='Exact image_sha256 returned by documents_get_pages.')],
        bbox: Annotated[list[float],Field(min_length=4,max_length=4,description='Normalized bounds [x0,y0,x1,y1], 0–1 of the full viewed page.')],
    )->ToolResult:
        """After inspecting actual page pixels, crop the requested region using its exact image hash. Return cropped pixels and an attachable reference. Preserve the original."""
        payload,images=await anyio.to_thread.run_sync(service.crop,file_ref,page_number,page_image_sha256,bbox)
        return result(payload,images)

    tools = (read_tool, spreadsheets_query, documents_get_pages, images_read, images_crop_page)
    annotations = ToolAnnotations(
        readOnlyHint=True, destructiveHint=False, idempotentHint=True, openWorldHint=True,
    )
    return {tool.name: tool.model_copy(update={"annotations": annotations}) for tool in tools}


DOCUMENT_TOOLS = document_tools(DOCUMENT_SERVICE)
