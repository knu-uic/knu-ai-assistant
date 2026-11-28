"""Compare OR retrieval policies using supplied gold rows, not model answers.

Configure DATABASE_URL and normal model settings, then run from server/api:
  python -m tools.evaluate_keyword_policy --dataset cases.json --output result.json
Gold cases are evaluation inputs only. No runtime query-specific rules are added.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import time
from pathlib import Path

from db.documents import search_chunks
from db.hybrid_search import search_keyword_documents
from embedding.embed import embed_query
from retrieval.diversity import diversify, relevance_order
from retrieval.hybrid import _vector_row
from retrieval.rerank import rerank_scores


def is_gold(row, expected):
    return (not expected.get('url') or row.get('url') == expected['url']) and (
        expected.get('content_id') is None or row.get('content_id') == expected['content_id']) and (
        not expected.get('sheet') or row['source'].get('sheet_name') == expected['sheet']) and all(
        text in row['content'] for text in expected['contains'])


def gold_rank(rows, expected):
    return next((i+1 for i, row in enumerate(rows) if is_gold(row, expected)), None)


def passage_key(row):
    value = json.dumps([row['content_id'], row['source'], row['embedding_text']], sort_keys=True, ensure_ascii=False)
    return hashlib.sha256(value.encode()).hexdigest()[:20]


def annotate_changes(policies):
    """Distinguish post-rerank promotion from damage due to candidate selection."""
    baseline = next(p for p in policies if p['boost']==0 and p['margin']==0)
    original = baseline['selected_gold_rank']
    for policy in policies:
        current = policy['selected_gold_rank']
        policy['top1_lost_vs_zero'] = baseline['top1_gold'] and not policy['top1_gold']
        policy['gold_demoted_vs_zero'] = original is not None and (current is None or current > original)


def evaluate(cases, boosts=(0., .01, .03, .05), margins=(0., .03, .05, .1)):
    output = []
    for case in cases:
        started = time.perf_counter()
        tick = time.perf_counter()
        vector = embed_query(case['query'])
        embedding_seconds = time.perf_counter() - tick
        filters = {key: case[key] for key in ('content_type', 'time_scope', 'year') if key in case}
        docs, total = search_keyword_documents(case['keywords'], match_mode='any', limit=None, **filters)
        vector_filters = {k: v for k, v in filters.items() if k != 'content_type' or v != 'all'}
        pools, sql_times, unique_passages = {}, {}, {}
        for boost in boosts:
            tick = time.perf_counter()
            rows = [_vector_row(r) for r in search_chunks(vector,
                content_ids=[d['content_id'] for d in docs] if docs else None, latest_only=True,
                keywords=case['keywords'] if docs else None, keyword_boost=boost, limit=50, **vector_filters)]
            sql_times[str(boost)] = time.perf_counter()-tick
            pools[boost] = rows
            for row in rows:
                unique_passages.setdefault(row['embedding_text'], None)
        # Share genuine reranker results across variants of the same query.
        # Each inference batch stays <=50 even if their union is larger.
        passages = list(unique_passages)
        tick = time.perf_counter()
        for start in range(0, len(passages), 50):
            batch = passages[start:start+50]
            scores = rerank_scores(case['query'], batch)
            if len(scores) != len(batch):
                raise ValueError('Reranker returned an unexpected result count')
            unique_passages.update(zip(batch, scores))
        reranker_seconds = time.perf_counter() - tick
        policies = []
        for boost, rows in pools.items():
            for row in rows:
                row['rerank_score'] = float(unique_passages[row['embedding_text']])
            pure = sorted(rows, key=lambda r: -r['rerank_score'])
            pure_rank = gold_rank(pure, case['expected'])
            for margin in margins:
                tick = time.perf_counter()
                selected = diversify(relevance_order(rows), score_key='rerank_score', margin=margin)
                select_ms = (time.perf_counter()-tick)*1000
                rank = gold_rank(selected, case['expected'])
                policies.append({'boost':boost, 'margin':margin,
                    'candidate_count':len(rows), 'gold_in_candidates':pure_rank is not None,
                    'pure_rerank_gold_rank':pure_rank, 'selected_gold_rank':rank,
                    'gold_in_first_15':rank is not None and rank <= 15,
                    'gold_in_first_5':rank is not None and rank <= 5,
                    'top1_gold':rank == 1,
                    'gold_demoted':rank is not None and pure_rank is not None and rank > pure_rank,
                    'gold_promoted':rank is not None and pure_rank is not None and rank < pure_rank,
                    'selected_passages':[passage_key(row) for row in selected],
                    'selection_ms':select_ms})
        annotate_changes(policies)
        output.append({'id':case['id'], 'query':case['query'], 'keywords':case['keywords'],
            'expected':case['expected'], 'matched_document_count':total,
            'semantic_fallback':not bool(docs), 'split':case.get('split'),
            'sql_seconds':sql_times, 'distinct_reranker_passages':len(passages),
            'embedding_seconds':embedding_seconds, 'reranker_seconds':reranker_seconds,
            'passages':{passage_key(row):{key:row.get(key) for key in
                ('content_id','url','title','content','source','rerank_score','chunk_direct_match_count','location_tier','title_match_count')}
                for rows in pools.values() for row in rows},
            'policies':policies, 'seconds':time.perf_counter()-started})
        print(f"{case['id']}: {total} matching documents; evaluated {len(policies)} policies", flush=True)
    summary = []
    for boost in boosts:
        for margin in margins:
            results = [next(p for p in case['policies'] if p['boost']==boost and p['margin']==margin) for case in output]
            summary.append({'boost':boost,'margin':margin, 'case_count':len(results),
                **{key:sum(p[key] for p in results) for key in
                   ('gold_in_candidates','gold_in_first_5','gold_in_first_15','top1_gold','gold_demoted','gold_promoted',
                    'top1_lost_vs_zero','gold_demoted_vs_zero')}})
    return {'scope':'Real stored chunks and models; supplied keywords, not LLM-selected tools. Rank evaluation excludes response text budget and UI.',
        'cases':output, 'summary':summary}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--dataset',type=Path,required=True)
    parser.add_argument('--output',type=Path,required=True)
    args = parser.parse_args()
    result = evaluate(json.loads(args.dataset.read_text()))
    args.output.parent.mkdir(parents=True,exist_ok=True)
    args.output.write_text(json.dumps(result,ensure_ascii=False,indent=2))


if __name__ == '__main__':
    main()
