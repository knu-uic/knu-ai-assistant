"""Explicit review records, never the model's internal reasoning/thought field."""
from typing import Annotated, Literal
from uuid import UUID
from pydantic import BaseModel, ConfigDict, Field, model_validator


class StrictModel(BaseModel):
    model_config = ConfigDict(extra='forbid')


class Evidence(StrictModel):
    quote: Annotated[str, Field(min_length=1, max_length=1200)]
    evidence_id: Annotated[UUID | None, Field(description='Use null for quotes from the current section. For earlier evidence use only a UUID returned by a fresh evidence lookup, not a document number.')] = None


class Finding(StrictModel):
    statement: Annotated[str, Field(min_length=1, max_length=600)]
    evidence: Annotated[list[Evidence], Field(min_length=1, max_length=4)]


class Operand(Evidence):
    numeric_text: Annotated[str, Field(min_length=1, max_length=40)]


class Calculation(StrictModel):
    operation: Literal['sum','difference','percent_change']
    operands: Annotated[list[Operand], Field(min_length=2, max_length=8,
        description='For difference/percent_change use [baseline, comparison]. For sum supply the list of terms.')]
    # No model-provided answer: the server computes it from verified operands.

    @model_validator(mode='after')
    def arity(self):
        if self.operation != 'sum' and len(self.operands) != 2:
            raise ValueError('difference/percent_change에는 기준값, 비교값 2개가 필요합니다.')
        return self


class ReviewRecord(StrictModel):
    findings: Annotated[list[Finding], Field(max_length=12)] = []
    unresolved: Annotated[list[Annotated[str, Field(max_length=400)]], Field(max_length=8)] = []
    calculations: Annotated[list[Calculation], Field(max_length=4)] = []
    lookup_query: Annotated[str | None, Field(min_length=1, max_length=120)] = None
    lookup_ids: Annotated[list[UUID], Field(max_length=4)] = []
    lookup_offset: Annotated[int, Field(ge=0, le=100000)] = 0

    @model_validator(mode='after')
    def lookup_is_not_a_commit(self):
        if self.lookup_query and self.lookup_ids:
            raise ValueError('lookup_query 또는 lookup_ids 중 하나만 사용하세요.')
        if self.lookup_ids and self.lookup_offset:
            raise ValueError('lookup_ids는 offset을 사용하지 않습니다.')
        # A lookup response may contain provisional notes. The walker processes
        # only the lookup and NEVER commits those provisional records.
        return self
