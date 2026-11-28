"""User-facing tool names and final outcomes shared by live chat and history."""
import re
from uuid import UUID

from interfaces.http.schemas.conversations import MAX_HISTORY_MESSAGE_LENGTH


LABELS = {
    "knu_documents_list": "학교 공지 목록 조회",
    "knu_documents_lookup": "학교 공지·교과과정 조회",
    "knu_documents_search": "학교 자료 검색",
    "knu_documents_curriculum": "교과과정 조회",
    "documents_read": "문서 원문 읽기",
    "documents_get_pages": "문서 페이지 이미지 보기",
    "spreadsheets_query": "스프레드시트 조회",
    "images_read": "첨부 이미지 보기",
    "images_crop_page": "페이지 이미지 영역 자르기",
    "knu_student_data_get": "학사·수강 정보 조회",
    "knu_tasks_list": "할 일 목록 조회",
    "knu_prepare_online_counseling": "온라인 상담 준비",
    "knu_counseling_job_status": "온라인 상담 상태 확인",
    "context_recall": "이전 대화 자료 확인",
    "knu_documents": "학교 자료 조회",
    "knu_list_lms_tasks": "할 일 목록 조회",
    "knu_list_lms_courses": "수강 과목 목록 조회",
    "knu_get_portal_academic_data": "학사 정보 조회",
}


def tool_label(name):
    return LABELS.get(name, name)


def finished_tools(entries):
    tools = {}
    for entry in entries:
        name, status = entry.get("name"), entry.get("status")
        if not isinstance(name, str) or not re.fullmatch(r"[a-zA-Z0-9_.-]{1,120}", name):
            continue
        if status not in ("completed", "failed"):
            continue
        try:
            identity = str(UUID(entry["id"]))
        except (KeyError, ValueError, AttributeError, TypeError):
            continue
        tools[identity] = {"id": identity, "label": tool_label(name), "status": status}
    return list(tools.values())


class TurnTimeline:
    """Ordered public items. Draft chunks and provider reasoning stay out of history."""

    def __init__(self):
        self.items = []
        self._drafts = {}
        self._started = set()
        self._finished = {}
        self._pending_text = []
        self._accepted_text = False
        self._draft_length = 0
        self._remaining = MAX_HISTORY_MESSAGE_LENGTH

    def _append(self, **item):
        record = {"seq": len(self.items) + 1, **item}
        self.items.append(record)
        return {"op": "item", "item": record}

    def _text(self, identity, phase, text):
        text = text.strip()[:self._remaining]
        if not text:
            return None
        self._remaining -= len(text)
        self._pending_text.append(text)
        phase = phase if phase in ("commentary", "partial_answer") else "interim"
        return self._append(type="text", id=identity, phase=phase, text=text)

    def observe(self, event):
        frames = []
        before = ""
        kind = event.get("type")
        if kind == "message.delta" and isinstance(event.get("text"), str):
            # Keep enough for live final streaming even when history's interim budget is used.
            text = event["text"][:max(0, MAX_HISTORY_MESSAGE_LENGTH - self._draft_length)]
            if text:
                identity = event.get("id") or f"draft-{len(self.items) + 1}"
                self._drafts.setdefault(identity, []).append(text)
                self._draft_length += len(text)
                frames.append({"op": "delta", "id": identity, "text": text})
        elif kind == "message.interim":
            self._accepted_text = True
            identity = str(event["id"])
            if frame := self._text(identity, event.get("phase"), event["text"]):
                frames.append(frame)
            self._drafts.pop(identity, None)
        elif kind == "state.changed" and event.get("status") == "streaming":
            frames.extend(self._reset_drafts())
            self._accepted_text = False
        elif kind == "tool.started":
            identity = str(event["id"])
            if identity not in self._started:
                if not self._accepted_text:
                    # Compatibility with event producers that only stream text deltas.
                    for draft_id, parts in self._drafts.items():
                        if frame := self._text(draft_id, None, "".join(parts)):
                            frames.append(frame)
                frames.extend(self._reset_drafts())
                before = "\n\n".join(self._pending_text)[:MAX_HISTORY_MESSAGE_LENGTH]
                self._pending_text.clear()
                self._started.add(identity)
                frames.append(self._append(type="tool_started", id=identity, label=tool_label(event["name"])))
        elif kind in ("tool.completed", "tool.failed"):
            identity = str(event["id"])
            status = "completed" if kind == "tool.completed" else "failed"
            if identity in self._started and self._finished.get(identity) != status:
                self._finished[identity] = status
                frames.append(self._append(type="tool_finished", id=identity, status=status))
        return frames, before

    def _reset_drafts(self):
        had_drafts = bool(self._drafts)
        self._drafts.clear()
        self._draft_length = 0
        return [{"op": "clear_drafts"}] if had_drafts else []

    def finish(self, final_id=None, *, duration_ms=None, context_usage=None):
        identity = final_id or next(reversed(self._drafts), "final")
        metadata = {"duration_ms": duration_ms} if duration_ms is not None else {}
        if context_usage is not None:
            metadata["context_usage"] = context_usage
        self._append(type="final_answer", id=identity, **metadata)
        return self.items

    def completed(self, entries):
        tools = {tool["id"]: tool for tool in finished_tools(entries)}
        ordered, pending = [], []
        for item in self.items:
            if item["type"] == "text":
                pending.append(item["text"])
            elif item["type"] == "tool_started":
                tool = tools.pop(item["id"], None)
                if tool:
                    if pending:
                        tool["text_before"] = "\n\n".join(pending)[:MAX_HISTORY_MESSAGE_LENGTH]
                    ordered.append(tool)
                pending.clear()
        return ordered + list(tools.values())
