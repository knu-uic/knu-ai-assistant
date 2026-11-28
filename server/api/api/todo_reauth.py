"""Reconnect to stale to-do sources inside the authenticated student's chat."""

import asyncio
from collections.abc import Awaitable, Callable

import anyio
from cryptography.fernet import InvalidToken
from redis.exceptions import RedisError

from api.auth_sessions import load_todo_password, migrate_todo_password
from api.todo_refresh import TodoSource
from config import PORTAL_SYNC_TIMEOUT_SECONDS
from db.users import get_user


class ChatTodoReauth:
    def __init__(self, student_id: str, session_id: str, emit: Callable[[], Awaitable[None]]):
        self.student_id = student_id
        self.session_id = session_id
        self.emit = emit
        self.lock = asyncio.Lock()
        self.result: dict[str, str] | None = None

    async def request(self, sources: list[TodoSource]) -> dict[str, str]:
        # Parallel tool calls from the model share one attempt in this turn.
        async with self.lock:
            if self.result is None:
                self.result = await self._refresh(sources)
            return self.result

    async def _refresh(self, sources: list[TodoSource]) -> dict[str, str]:
        from sync.todo_reauth import refresh_with_password

        try:
            if not await anyio.to_thread.run_sync(get_user, self.student_id):
                return {}
            await anyio.to_thread.run_sync(migrate_todo_password, self.student_id, self.session_id)
            password = await anyio.to_thread.run_sync(load_todo_password, self.student_id, self.session_id)
        except (RedisError, OSError, InvalidToken):
            return {}
        if not password:
            return {}
        await self.emit()
        results: dict[str, str] = {}

        async def refresh(source: TodoSource):
            try:
                results[source] = await anyio.to_thread.run_sync(refresh_with_password, self.student_id, source, password)
            except Exception:
                results[source] = "refresh_failed"

        with anyio.move_on_after(PORTAL_SYNC_TIMEOUT_SECONDS):
            async with anyio.create_task_group() as group:
                for source in sources:
                    group.start_soon(refresh, source)
        return results
