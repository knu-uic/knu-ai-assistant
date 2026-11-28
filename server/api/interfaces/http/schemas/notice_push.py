from typing import Annotated, Literal

from pydantic import BaseModel, ConfigDict, Field


class NoticePushRegistration(BaseModel):
    model_config = ConfigDict(extra="forbid")
    token: str = Field(min_length=20, max_length=512, pattern=r"^[A-Za-z0-9:_-]+$")
    notice_scope: Literal["all", "common", "department"]
    departments: list[Annotated[str, Field(min_length=1, max_length=100)]] = Field(max_length=100)
