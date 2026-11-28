"""FIFO of validated notice downloads shared by the manager and the crawler."""

import json
from uuid import uuid4

from workers.crawl_control import (
    MANUAL_NOTICE_JOB_PREFIX,
    NOTICE_CRAWL_ACTIVE_KEY,
    NOTICE_CRAWL_PENDING_KEY,
)

QUEUE_KEY = "notice-crawl:downloads"
URLS_KEY = "notice-crawl:download-urls"

_ADD = """
local batch = cjson.decode(ARGV[1])
local accepted = {}
local duplicate = {}
for _, row in ipairs(batch.rows) do
    if redis.call('SADD', KEYS[2], row.url) == 1 then
        table.insert(accepted, row)
    else
        table.insert(duplicate, row.url)
    end
end
if #accepted > 0 then
    batch.rows = accepted
    redis.call('RPUSH', KEYS[1], cjson.encode(batch))
end
return cjson.encode({count=#accepted, duplicate=duplicate})
"""

_FINISH = """
local first = redis.call('LINDEX', KEYS[1], 0)
if not first then return 0 end
local batch = cjson.decode(first)
if batch.id ~= ARGV[1] then return 0 end
for _, row in ipairs(batch.rows) do
    redis.call('SREM', KEYS[2], row.url)
end
redis.call('LPOP', KEYS[1])
return 1
"""

_RELEASE_PENDING = """
if redis.call('GET', KEYS[1]) == ARGV[1] then
    return redis.call('DEL', KEYS[1])
end
return 0
"""


async def add_downloads(redis, request: dict, targets: list) -> dict:
    batch_id = f"{MANUAL_NOTICE_JOB_PREFIX}-{uuid4().hex}"
    rows = [
        {"url": url, "source_code": code, "title": title, "source_name": name}
        for url, code, title, name, _ in targets
    ]
    batch = {"id": batch_id, "request": request, "rows": rows}
    result = json.loads(await redis.eval(_ADD, 2, QUEUE_KEY, URLS_KEY, json.dumps(batch, ensure_ascii=False)))
    return {
        "job_id": batch_id if result["count"] else None,
        "accepted_count": result["count"],
        "already_queued_urls": list(result["duplicate"]),
    }


def batch_request(batch: dict) -> dict:
    return {
        **batch["request"],
        "notice_urls": [row["url"] for row in batch["rows"]],
        "source_codes": list(dict.fromkeys(row["source_code"] for row in batch["rows"])),
    }


async def first_download(redis) -> dict | None:
    value = await redis.lindex(QUEUE_KEY, 0)
    return json.loads(value) if value else None


async def pending_downloads(redis) -> list[dict]:
    return [json.loads(value) for value in await redis.lrange(QUEUE_KEY, 0, -1)]


async def release_download_reservation(redis, job_id: str) -> None:
    await redis.eval(_RELEASE_PENDING, 1, NOTICE_CRAWL_PENDING_KEY, job_id)


async def finish_downloads(redis, batch_id: str) -> None:
    await redis.eval(_FINISH, 2, QUEUE_KEY, URLS_KEY, batch_id)


async def dispatch_downloads(redis) -> bool:
    if await redis.exists(NOTICE_CRAWL_ACTIVE_KEY) or not await first_download(redis):
        return False
    job_id = f"{MANUAL_NOTICE_JOB_PREFIX}-{uuid4().hex}"
    if not await redis.set(NOTICE_CRAWL_PENDING_KEY, job_id, ex=300, nx=True):
        return False
    dispatched = False
    try:
        if not await redis.exists(NOTICE_CRAWL_ACTIVE_KEY) and (batch := await first_download(redis)):
            job = await redis.enqueue_job("poll_notices", batch_request(batch), False, batch, _job_id=job_id)
            dispatched = job is not None
        return dispatched
    finally:
        if not dispatched:
            await release_download_reservation(redis, job_id)
