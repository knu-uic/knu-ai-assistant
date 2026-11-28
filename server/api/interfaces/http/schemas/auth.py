"""Authentication transport schemas."""

from pydantic import BaseModel, ConfigDict, Field, SecretStr, field_validator


class PortalLoginRequest(BaseModel):
    student_id: str = Field(min_length=1, max_length=20)
    password: str = Field(min_length=1, max_length=128)
    automatic_todo_reauth: bool = False


class TokenResponse(BaseModel):
    access_token: str
    token_type: str = "bearer"


class SchoolCredentialsRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    password: SecretStr = Field(min_length=1, max_length=128)
    replace: bool = False


class DeviceLoginRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    student_id: str = Field(pattern=r"^[0-9]{5,20}$")
    lms_cookie: SecretStr = Field(min_length=1, max_length=16384)

    @field_validator("lms_cookie")
    @classmethod
    def valid_cookie(cls, value):
        if any(ord(c) < 32 or ord(c) > 126 for c in value.get_secret_value()):
            raise ValueError("Invalid session cookie")
        return value
