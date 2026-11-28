"""Cheap, deterministic soft document targets over already-scored chunks."""
from collections import Counter


def keyword_metric(row):
    """Keep direct coverage, direct location, and title context independent."""
    return (row.get('chunk_direct_match_count', 0), row.get('location_tier', 0),
            row.get('title_match_count', 0))


def relevance_order(rows):
    """The same deterministic reranker tie handling in production and evals."""
    return sorted(rows, key=lambda r: (-r['rerank_score'],
        *(-v for v in keyword_metric(r)), r['content_id']))


def diversify(rows, *, score_key, margin, document_target=5, per_document_target=3):
    """Keep every row. A lower score can overtake the best by at most margin.

    rows must already be relevance-sorted. Never mix vector and reranker scales.
    With no comparable reranker scores the caller preserves the original order.
    """
    pending = list(rows)
    counts = Counter()
    ordered = []
    while pending:
        best = max(row[score_key] for row in pending)
        near = [i for i, row in enumerate(pending)
                if best - row[score_key] <= margin + 1e-12]

        def preference(i):
            count = counts[pending[i]['content_id']]
            return (*(-v for v in keyword_metric(pending[i])),
                    not (len(counts) < document_target and count == 0),
                    count >= per_document_target, -pending[i][score_key], i)

        chosen = pending.pop(min(near, key=preference))
        counts[chosen['content_id']] += 1
        ordered.append(chosen)
    return ordered
