"""Refresh stale to-do sources through the server's authenticated sync worker."""

import time
from collections.abc import Awaitable, Callable
from contextvars import ContextVar
from typing import Literal

import anyio
from arq.jobs import Job, JobStatus
from redis.exceptions import RedisError

from api.jobs import get_arq_pool

TodoSource = Literal["lms", "portal_reports"]
TODO_SOURCES: tuple[TodoSource, ...] = ("lms", "portal_reports")
TODO_REAUTH: ContextVar[Callable[[list[TodoSource]], Awaitable[dict[str, str]]] | None] = ContextVar(
    "knu_todo_reauth", default=None,
)
_MAX_AGE_MS = 60 * 60 * 1000
_REFRESH_WAIT_SECONDS = 30


def observed_at(snapshot: dict | None, source: TodoSource) -> int | None:
    return (snapshot or {}).get(f"{source}_observed_at")


def is_fresh(timestamp: int | None) -> bool:
    return timestamp is not None and 0 <= time.time_ns() // 1_000_000 - timestamp < _MAX_AGE_MS


async def refresh_todo_source(student_id: str, source: TodoSource, *, wait_seconds: float | None = None) -> str:
    """Wait briefly for a shared job. A slow read continues and saves in the worker."""
    scheduled = False
    try:
        with anyio.move_on_after(_REFRESH_WAIT_SECONDS if wait_seconds is None else wait_seconds):
            pool = await get_arq_pool()
            job_id = f"todo-refresh:{source}:{student_id}"
            job = Job(job_id, redis=pool)
            if await job.status() == JobStatus.not_found:
                await pool.enqueue_job("refresh_todo_source", student_id, source, _job_id=job_id)
            scheduled = True
            while True:
                result = await job.result_info()
                if result is not None:
                    if not result.success:
                        return "refresh_failed"
                    return result.result
                await anyio.sleep(0.25)
    except (RedisError, OSError):
        return "refresh_failed"
    return "refreshing" if scheduled else "refresh_failed"
