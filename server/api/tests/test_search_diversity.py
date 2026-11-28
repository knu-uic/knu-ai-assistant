import pytest

from retrieval.diversity import diversify


def row(doc, score, label=''):
    return {'content_id': doc, 'rerank_score': score, 'label': label}


def ordered(rows, margin=.1, **kwargs):
    return diversify(sorted(rows, key=lambda r: -r['rerank_score']),
                     score_key='rerank_score', margin=margin, **kwargs)


def test_high_scoring_fourth_chunk_beats_irrelevant_new_document():
    result = ordered([row(1, s) for s in [1, .98, .96, .9]] + [row(2, .1)])
    assert [r['content_id'] for r in result] == [1, 1, 1, 1, 2]


def test_new_document_wins_only_inside_score_band():
    rows = [row(1, .9), row(2, .8)]
    # Both are new: the higher relevance row wins first.
    assert ordered(rows, margin=.12)[0]['content_id'] == 1
    result = ordered([row(1, .99), row(1, .9), row(2, .8)], margin=.12)
    assert [r['content_id'] for r in result] == [1, 2, 1]
    assert [r['content_id'] for r in ordered([row(1, .99), row(1, .9), row(2, .8)], margin=.05)] == [1, 1, 2]


def test_sixth_document_and_fourth_chunk_are_never_dropped():
    rows = [row(d, .95) for d in range(1, 7)] + [row(1, .94, str(i)) for i in range(4)]
    result = ordered(rows)
    assert len(result) == len(rows)
    assert set(r['content_id'] for r in result) == set(range(1, 7))
    assert sum(r['content_id'] == 1 for r in result) == 5


def test_three_is_a_soft_target_when_document_target_already_reached():
    rows = [row(1, 1)] + [row(1, .9, str(i)) for i in range(4)] + [row(2, .85)]
    result = ordered(rows, document_target=1)
    assert [r['content_id'] for r in result[:4]] == [1, 1, 1, 2]


def test_zero_margin_preserves_strict_score_order_and_no_rows_are_mutated():
    rows = [row(1, .99), row(1, .9), row(2, .8)]
    assert ordered(rows, margin=0) == rows
    assert len(rows) == 3


def test_diversity_never_promotes_a_row_beyond_its_allowed_score_gap():
    rows = [row(i % 7, .99 - i * .009, str(i)) for i in range(50)]
    result = ordered(rows, margin=.07)
    pending = list(rows)
    for chosen in result:
        assert max(r['rerank_score'] for r in pending) - chosen['rerank_score'] <= .07 + 1e-12
        pending.remove(chosen)


def test_actual_chunk_keyword_match_precedes_document_diversity_only_inside_band():
    rows = [dict(row(1,.99),chunk_direct_match_count=0),
            dict(row(1,.9),chunk_direct_match_count=1), dict(row(2,.89),chunk_direct_match_count=0)]
    result = ordered(rows, margin=.05)
    assert [r['content_id'] for r in result] == [1,1,2]
    # A weak keyword hit cannot overtake a much more relevant chunk.
    rows[1]['rerank_score'] = .1
    assert ordered(rows, margin=.05)[0]['rerank_score'] == .99


def test_direct_coverage_precedes_location_and_title_context():
    attachment = dict(row(1,.95), chunk_direct_match_count=2,location_tier=1,title_match_count=0)
    body = dict(row(2,.95), chunk_direct_match_count=1,location_tier=2,title_match_count=0)
    title = dict(row(3,.95), chunk_direct_match_count=0,location_tier=0,title_match_count=8)
    assert ordered([title,body,attachment], margin=.03) == [attachment,body,title]
    body['chunk_direct_match_count'] = 2
    assert ordered([title,body,attachment], margin=.03) == [body,attachment,title]


def test_no_top_one_protection_rule_is_added():
    first = dict(row(1,.95),chunk_direct_match_count=0)
    second = dict(row(2,.93),chunk_direct_match_count=2)
    assert ordered([first,second],margin=.03)[0] == second
    assert ordered([first,second],margin=0)[0] == first
