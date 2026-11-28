"""Authenticated document-data API requests; no executable operation names."""
from typing import Annotated, Literal
from pydantic import BaseModel,ConfigDict,Field,model_validator
from common_tools.spreadsheet_contracts import ExcelQueryArguments

Ref=Annotated[str,Field(min_length=1,max_length=2048)]


class StrictRequest(BaseModel):
    model_config=ConfigDict(extra='forbid')


class ReadRequest(StrictRequest):
    source_ref:Annotated[str|None,Field(min_length=1,max_length=256)]=None
    document_ref:Ref|None=None
    file_ref:Ref|None=None
    page_start:Annotated[int|None,Field(ge=1)]=None
    page_end:Annotated[int|None,Field(ge=1)]=None
    max_chars:Annotated[int|None,Field(ge=1000,le=120000)]=None
    start_block:Annotated[int,Field(ge=1)]=1
    end_block:Annotated[int|None,Field(ge=1)]=None
    start_row:Annotated[int|None,Field(ge=1)]=None
    end_row:Annotated[int|None,Field(ge=1)]=None
    scope:Literal['body','attachments','document','attachment']|None=None
    source_hash:Annotated[str|None,Field(pattern='^[a-f0-9]{64}$')]=None


class FileRequest(StrictRequest):
    file_ref:Ref


class PagesRequest(FileRequest):
    page_start:Annotated[int,Field(ge=1)]
    page_end:Annotated[int|None,Field(ge=1)]=None

    @model_validator(mode='after')
    def range(self):
        end=self.page_end if self.page_end is not None else self.page_start
        if end<self.page_start or end-self.page_start>=4:
            raise ValueError('한 번에 연속 1~4페이지를 요청하세요.')
        return self


class ImageRequest(StrictRequest):
    image_ref:Ref


class CropRequest(FileRequest):
    page_number:Annotated[int,Field(ge=1)]
    page_image_sha256:Annotated[str,Field(pattern='^[a-f0-9]{64}$')]
    bbox:Annotated[list[Annotated[float,Field(ge=0,le=1,allow_inf_nan=False)]],Field(min_length=4,max_length=4)]


class SpreadsheetRequest(ExcelQueryArguments):
    file_ref:Ref
