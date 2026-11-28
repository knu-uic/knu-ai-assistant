"""FCM transport for the notice outbox. Credentials stay on the server."""

import asyncio
from collections import Counter
from functools import lru_cache
import json
import logging
import os
from pathlib import Path
from time import monotonic

import httpx

from db import notice_push

log = logging.getLogger(__name__)
_SCOPE = "https://www.googleapis.com/auth/firebase.messaging"


def project_id() -> str:
    configured = os.getenv("KNU_FCM_PROJECT_ID", "").strip()
    if configured:
        return configured
    path = os.getenv("KNU_FCM_CREDENTIALS")
    return _local_project(path) if path else ""


@lru_cache(maxsize=1)
def _local_project(path: str) -> str:
    try:
        return str(json.loads(Path(path).read_text())["project_id"])
    except (OSError, ValueError, KeyError):
        return ""


@lru_cache(maxsize=1)
def _credentials():
    from google.auth import default

    if path := os.getenv("KNU_FCM_CREDENTIALS"):
        from google.oauth2.service_account import Credentials

        return Credentials.from_service_account_file(path, scopes=[_SCOPE])
    return default(scopes=[_SCOPE])[0]


def _authorization() -> str:
    from google.auth.transport.requests import Request

    credentials = _credentials()
    if not credentials.valid:
        credentials.refresh(Request())
    return f"Bearer {credentials.token}"


async def _send(client: httpx.AsyncClient, url: str, authorization: str, delivery) -> str:
    _, subscription_id, _, token, content_id, title = delivery
    if content_id is None:
        return "skip"
    try:
        response = await client.post(url, headers={"Authorization": authorization}, json={"message": {
            "token": token,
            "data": {
                "type": "knu_notice", "subscription_id": str(subscription_id),
                "notice_id": str(content_id), "title": title[:140],
            },
            "android": {"priority": "HIGH", "ttl": "86400s"},
        }})
    except httpx.RequestError:
        return "retry"
    if response.is_success:
        return "sent"
    try:
        details = response.json().get("error", {}).get("details", [])
    except ValueError:
        details = []
    if any(detail.get("errorCode") in ("UNREGISTERED", "SENDER_ID_MISMATCH") for detail in details):
        return "unregistered"
    return "retry" if response.status_code in (401, 403, 429) or response.status_code >= 500 else "failed"


async def dispatch_notice_push(_ctx: dict) -> dict:
    project = project_id()
    if not project:
        return {"enabled": False}
    await asyncio.to_thread(notice_push.match_events)
    # Refresh credentials only when there is work. A failed auth attempt releases the batch
    # through the same retry policy instead of leaving its lease held.
    deliveries = await asyncio.to_thread(notice_push.claim_deliveries, 400)
    if not deliveries:
        return {"sent": 0}
    try:
        authorization = await asyncio.to_thread(_authorization)
    except Exception as exc:
        log.warning("FCM authorization failed (%s)", type(exc).__name__)
        await asyncio.to_thread(notice_push.finish_deliveries, [(row, "retry") for row in deliveries])
        return {"sent": 0, "retry": len(deliveries)}
    url = f"https://fcm.googleapis.com/v1/projects/{project}/messages:send"
    gate = asyncio.Semaphore(24)
    counts = Counter()
    deadline = monotonic() + 22
    async with httpx.AsyncClient(timeout=7, follow_redirects=False) as client:
        async def send(row):
            async with gate:
                return row, await _send(client, url, authorization, row)

        while deliveries:
            results = await asyncio.gather(*(send(row) for row in deliveries))
            await asyncio.to_thread(notice_push.finish_deliveries, results)
            batch = Counter(result for _, result in results)
            counts.update(batch)
            if monotonic() >= deadline or batch["retry"] > len(results) // 2:
                break
            deliveries = await asyncio.to_thread(notice_push.claim_deliveries, 400)
    return dict(counts)
