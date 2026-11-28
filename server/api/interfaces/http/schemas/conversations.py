"""Portable KNU PICK history contract; server owns identity and timestamps."""
from datetime import datetime
from typing import Annotated, Literal
from uuid import UUID

from pydantic import BaseModel, ConfigDict, Field, model_validator

MAX_HISTORY_MESSAGE_LENGTH = 100_000


class HistoryMessage(BaseModel):
    model_config = ConfigDict(extra="forbid")
    role: Literal["user", "assistant"]
    content: str = Field(min_length=1, max_length=MAX_HISTORY_MESSAGE_LENGTH)


class ToolActivity(BaseModel):
    id: UUID
    label: str = Field(min_length=1, max_length=120)
    status: Literal["completed", "failed"]
    text_before: str = Field(default="", max_length=MAX_HISTORY_MESSAGE_LENGTH, exclude_if=lambda text: not text)


class TimelineItem(BaseModel):
    seq: int = Field(ge=1)
    id: str = Field(min_length=1, max_length=256)


class TimelineText(TimelineItem):
    type: Literal["text"]
    phase: Literal["commentary", "partial_answer", "interim"]
    text: str = Field(min_length=1, max_length=MAX_HISTORY_MESSAGE_LENGTH)


class TimelineToolStarted(TimelineItem):
    type: Literal["tool_started"]
    label: str = Field(min_length=1, max_length=120)


class TimelineToolFinished(TimelineItem):
    type: Literal["tool_finished"]
    status: Literal["completed", "failed"]


class ContextUsage(BaseModel):
    provider: str
    model: str
    window: int = Field(gt=0)
    input_tokens: int | None = Field(default=None, ge=0)
    estimated: bool = False


class TimelineFinalAnswer(TimelineItem):
    type: Literal["final_answer"]
    duration_ms: int | None = Field(default=None, ge=0, exclude_if=lambda value: value is None)
    context_usage: ContextUsage | None = Field(default=None, exclude_if=lambda value: value is None)


ChatTimelineEvent = Annotated[TimelineText | TimelineToolStarted | TimelineToolFinished | TimelineFinalAnswer,
                              Field(discriminator="type")]


class SavedHistoryMessage(HistoryMessage):
    tool_activity: list[ToolActivity] = Field(default_factory=list, exclude_if=lambda tools: not tools)
    timeline: list[ChatTimelineEvent] = Field(default_factory=list, exclude_if=lambda events: not events)


class ConversationWrite(BaseModel):
    model_config = ConfigDict(extra="forbid")
    title: str = Field(min_length=1, max_length=100)
    source: Literal["school", "personal"] = "personal"
    messages: list[HistoryMessage] = Field(max_length=10000)

    @model_validator(mode="after")
    def bounded_payload(self):
        if sum(len(message.content) for message in self.messages) > 1000000:
            raise ValueError("대화 기록은 100만 자 이하로 저장할 수 있습니다.")
        return self


class ConversationCreate(ConversationWrite):
    id: UUID | None = None


class ConversationUpdate(ConversationWrite):
    revision: int = Field(ge=1)


class ConversationSummary(BaseModel):
    id: UUID
    title: str
    source: Literal["school", "personal"]
    revision: int
    created_at: datetime
    updated_at: datetime


class Conversation(ConversationSummary):
    messages: list[SavedHistoryMessage]
    total_messages: int | None = None
    oldest_index: int | None = None
    has_older: bool = False


class ConversationPage(BaseModel):
    items: list[ConversationSummary]
    next_cursor: str | None = None


class LegacyConversation(ConversationWrite):
    legacy_key: str = Field(min_length=1, max_length=128)


class HistoryImport(BaseModel):
    model_config = ConfigDict(extra="forbid")
    items: list[LegacyConversation] = Field(min_length=1, max_length=20)

    @model_validator(mode="after")
    def bounded_import(self):
        if sum(len(message.content) for item in self.items for message in item.messages) > 1000000:
            raise ValueError("한 번에 가져올 대화 기록은 100만 자 이하입니다.")
        return self
