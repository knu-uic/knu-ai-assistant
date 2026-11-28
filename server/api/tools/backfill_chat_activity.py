"""Recover displayable KNU chat tool activity from completed, linked agent snapshots."""
import argparse
import asyncio
from collections import Counter, defaultdict
import hashlib
import json
from uuid import UUID, uuid5

from psycopg.types.json import Jsonb

from adapters.agent_runtime import conversation_session_key, session_root
from api.chat_activity import finished_tools
from db.pool import pool


def _read_snapshot(path):
    try:
        with path.open("rb") as handle:
            state = json.load(handle)
    except (OSError, ValueError):
        return {}
    return state if isinstance(state, dict) else {}


def _previous_snapshot(root, state, seen):
    try:
        snapshot = str(UUID(state["turnSnapshot"]))
    except (KeyError, TypeError, AttributeError, ValueError):
        return {}
    if snapshot in seen:
        return {}
    seen.add(snapshot)
    return _read_snapshot(root / "snapshots" / f"{snapshot}.json")


def _matches(state, question, answer):
    turn = state.get("turn") or {}
    return (turn.get("stage") == "completed"
            and turn.get("questionHash") == hashlib.sha256(question.encode()).hexdigest()
            and (turn.get("result") or {}).get("reply") == answer)


def _legacy_activity(state, question):
    turn = state["turn"]
    messages = state.get("messages", [])
    start = next((idx for idx in range(len(messages) - 1, -1, -1)
                  if messages[idx].get("role") == "user" and not messages[idx].get("_memory")), None)
    if start is None or messages[start].get("content") != question:
        return []

    entries = []
    rounds = 0
    batch = None
    for message in messages[start + 1:]:
        role = message.get("role")
        if role == "assistant":
            if batch:
                return []
            calls = message.get("tool_calls") or []
            batch = defaultdict(list)
            if calls:
                rounds += 1
                for call in calls:
                    batch[call["id"]].append(call["function"]["name"])
        elif role == "tool":
            ids = message.get("tool_call_id")
            if not batch or len(batch.get(ids, [])) != 1:
                return []
            name = batch.pop(ids)[0]
            if message.get("name") == name:
                status = "completed"
            else:
                try:
                    result = json.loads(message.get("content", ""))
                except (TypeError, ValueError):
                    return []
                if ("name" in message or not isinstance(result, dict)
                        or not isinstance(result.get("error"), str)):
                    return []
                status = "failed"
            entries.append({"id": str(uuid5(UUID(turn["id"]), str(len(entries)))),
                            "name": name, "status": status})
    if batch or rounds != turn["result"].get("toolRounds"):
        return []
    return finished_tools(entries)


def recover_messages(student_id, conversation_id, messages, context, last_request_id):
    key = conversation_session_key(student_id, conversation_id)
    if context.get("home_key") != key:
        return messages, 0
    root = session_root(student_id, key)
    state = _read_snapshot(root / "state.json")
    seen = set()
    if (state.get("turn") or {}).get("id") != str(last_request_id):
        state = _previous_snapshot(root, state, seen)
    if (state.get("turn") or {}).get("id") != str(last_request_id):
        return messages, 0

    pairs = Counter((first["content"], second["content"])
                    for first, second in zip(messages, messages[1:])
                    if first["role"] == "user" and second["role"] == "assistant")
    updated = messages.copy()
    recovered = 0
    for index in range(len(messages) - 1, 0, -2):
        first, second = messages[index - 1:index + 1]
        question, answer = first["content"], second["content"]
        if first["role"] != "user" or second["role"] != "assistant" or not _matches(state, question, answer):
            break
        # The database anchors the latest request. Older duplicate text pairs
        # have no per-message request ID and do not supply independent evidence.
        if not second.get("tool_activity") and (index == len(messages) - 1 or pairs[question, answer] == 1):
            turn = state["turn"]
            activity = (finished_tools(turn["toolActivity"]) if "toolActivity" in turn
                        else _legacy_activity(state, question))
            if activity:
                updated[index] = {**second, "tool_activity": activity}
                recovered += 1
        state = _previous_snapshot(root, state, seen)
    return updated, recovered


async def backfill(*, apply=False):
    scanned = conversations = restored = changed = 0
    cursor = None
    while True:
        async with pool.connection() as conn:
            rows = await (await conn.execute(
                "SELECT id,student_id,revision,messages,context_state,last_request_id "
                "FROM student_chat_conversation WHERE context_state->>'engine'='codmes-agent' "
                "AND last_request_id IS NOT NULL AND (%s::uuid IS NULL OR id>%s) ORDER BY id LIMIT 25",
                (cursor, cursor),
            )).fetchall()
        if not rows:
            return scanned, conversations, restored, changed
        for identity, student, revision, messages, context, last_request_id in rows:
            scanned += 1
            try:
                updated, count = await asyncio.to_thread(
                    recover_messages, student, identity, messages, context, last_request_id,
                )
            except (KeyError, TypeError, AttributeError, ValueError):
                # Incomplete or unknown historical records cannot prove a match.
                continue
            if not count:
                continue
            if apply:
                async with pool.connection() as conn:
                    result = await conn.execute(
                        "UPDATE student_chat_conversation SET messages=%s WHERE id=%s AND student_id=%s "
                        "AND revision=%s AND last_request_id=%s AND messages=%s",
                        (Jsonb(updated), identity, student, revision, last_request_id, Jsonb(messages)),
                    )
                    if not result.rowcount:
                        changed += 1
                        continue
            conversations += 1
            restored += count
        cursor = rows[-1][0]


async def main(apply):
    await pool.open()
    try:
        scanned, conversations, restored, changed = await backfill(apply=apply)
        mode = "Applied" if apply else "Dry run"
        print(f"{mode}: {scanned} conversations scanned, {restored} answers in "
              f"{conversations} conversations matched, {changed} concurrently changed rows skipped.")
    finally:
        await pool.close()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apply", action="store_true", help="Save exactly matched activity. Default: dry run.")
    asyncio.run(main(parser.parse_args().apply))
