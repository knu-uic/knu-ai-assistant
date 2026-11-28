"""Read-only XLS/XLSX queries; column IDs come from workbook inspection."""
from typing import Annotated, Literal

from pydantic import BaseModel, ConfigDict, Field, StrictBool, StrictFloat, StrictInt, StrictStr, model_validator

Scalar = StrictStr | StrictInt | StrictFloat | StrictBool
Column = Annotated[str, Field(pattern=r'^[A-Z]{1,3}$', description='Excel column ID returned by inspect, e.g. G. Do not substitute a header name.')]


class ExcelFilter(BaseModel):
    model_config = ConfigDict(extra='forbid')
    column: Column
    operator: Literal['eq', 'ne', 'contains', 'gt', 'gte', 'lt', 'lte'] = 'eq'
    value: Scalar


class ExcelQueryArguments(BaseModel):
    model_config = ConfigDict(extra='forbid')
    action: Literal['inspect', 'rows', 'aggregate'] = 'inspect'
    sheet: str | None = None
    preview_start: Annotated[int, Field(ge=1)] = 1
    header_start: Annotated[int | None, Field(ge=1)] = None
    header_end: Annotated[int | None, Field(ge=1)] = None
    data_start: Annotated[int | None, Field(ge=1)] = None
    data_end: Annotated[int | None, Field(ge=1)] = None
    filters: Annotated[list[ExcelFilter], Field(max_length=10)] = []
    function: Literal['count', 'sum', 'mean', 'min', 'max'] | None = None
    column: Column | None = None
    first_last_column: Column | None = None
    offset: Annotated[int, Field(ge=0)] = 0
    limit: Annotated[int, Field(ge=1, le=50)] = 20

    @model_validator(mode='after')
    def valid_action(self):
        if self.action == 'inspect':
            if any(v is not None for v in (self.header_start, self.header_end, self.data_start, self.data_end,
                                           self.function, self.column, self.first_last_column)) or self.filters or self.offset or self.limit != 20:
                raise ValueError('inspect에는 attachment_id와 선택 sheet만 지정하세요.')
            return self
        if self.preview_start != 1:
            raise ValueError('preview_start는 inspect에서만 사용하세요.')
        if not self.sheet or self.header_start is None:
            raise ValueError('먼저 inspect로 시트·헤더를 확인하고 sheet와 header_start를 지정하세요.')
        end = self.header_end or self.header_start
        if end < self.header_start or end - self.header_start > 20:
            raise ValueError('헤더 행 범위가 잘못됐습니다(최대21행).')
        start = self.data_start or end + 1
        if start <= end or (self.data_end is not None and self.data_end < start):
            raise ValueError('데이터 범위는 헤더 뒤에서 시작하며 끝 행은 시작 행 이상이어야 합니다.')
        if self.action == 'aggregate':
            if self.function is None or (self.function != 'count' and self.column is None):
                raise ValueError('aggregate에는 function, 수치 집계에는 column이 필요합니다.')
            if self.function == 'count' and self.column is not None:
                raise ValueError('count는 일치하는 비어 있지 않은 데이터 행을 셉니다. column을 생략하세요.')
            if self.offset or self.limit != 20:
                raise ValueError('집계는 전체 데이터 범위를 사용합니다. offset·limit을 생략하세요.')
        elif any(v is not None for v in (self.function, self.column, self.first_last_column)):
            raise ValueError('rows에는 집계 인자를 넣지 마세요.')
        return self
