"""Pack stored text without cutting tables, charts or figures."""
from __future__ import annotations

from extractors.atomic_blocks import atomic_ranges


def safe_prefix(text: str, limit: int) -> str:
    end = min(len(text), max(0, limit))
    for start, stop in atomic_ranges(text):
        if start < end < stop:
            end = start
            break
    return text[:end]


def whole_chunk_page(rows: list[dict], offset: int, top_k: int, limit: int):
    """Advance by rank, returning the first unconsumed rank for the next call."""
    selected, oversized = [], []
    remaining, position = limit, offset
    while position < len(rows) and position - offset < top_k:
        row = rows[position]
        length = len(row["content"])
        if length > limit:
            oversized.append({**row, "content": None, "required_chars": length,
                              "reason": "chunk_exceeds_budget", "rank_offset": position})
            position += 1
        elif length > remaining:
            break
        else:
            selected.append(row)
            remaining -= length
            position += 1
    return selected, oversized, position if position < len(rows) else None
