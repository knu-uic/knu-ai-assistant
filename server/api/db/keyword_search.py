"""Literal keyword normalization and PostgreSQL source-search expressions."""
from __future__ import annotations

from datetime import date
import re
import unicodedata
from notice_deadlines import notice_status_condition, notice_today
from notice_metadata import department_match_names

# Context prefixes added for embedding must not masquerade as source matches.
SOURCE_TEXT = "substring(nc.content FROM COALESCE((nc.provenance->>'content_offset')::integer,0)+1)"
CHUNK_INDEX = f"CREATE INDEX IF NOT EXISTS idx_content_chunk_keyword ON content_chunk USING gin (({SOURCE_TEXT.replace('nc.', '')}) gin_trgm_ops)"
NORMALIZED_CHUNK_INDEX = f"CREATE INDEX IF NOT EXISTS idx_chunk_keyword_nfkc ON content_chunk USING gin ((normalize({SOURCE_TEXT.replace('nc.', '')}, NFKC)) gin_trgm_ops)"
NORMALIZED_SEGMENT_INDEX = "CREATE INDEX IF NOT EXISTS idx_segment_keyword_nfkc ON content_chunk_search USING gin ((normalize(embedding_text, NFKC)) gin_trgm_ops)"


def normalize_keywords(keywords):
    if not isinstance(keywords, (list, tuple)) or not 1 <= len(keywords) <= 8:
        raise ValueError("검색어는 1–8개여야 합니다.")
    result, seen = [], set()
    for value in keywords:
        if not isinstance(value, str):
            raise ValueError("검색어는 문자열이어야 합니다.")
        value = unicodedata.normalize("NFKC", value).strip()
        if not value or len(value) > 80 or "\x00" in value:
            raise ValueError("검색어마다 비어 있지 않은 80자 이하 문자열을 입력하세요.")
        if value.casefold() not in seen:
            result.append(value)
            seen.add(value.casefold())
    return result


def keyword_pattern(term):
    return re.escape(term)


def _parameters(keywords, mode):
    terms = normalize_keywords(keywords)
    if mode not in {"all", "any"}:
        raise ValueError("match_mode는 all 또는 any여야 합니다.")
    params = {}
    for i, term in enumerate(terms):
        params[f"term{i}"] = term
        params[f"like{i}"] = "%" + term.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        params[f"excerpt{i}"] = "(?i)[\\s\\S]{0,100}(?:" + keyword_pattern(term) + ")[\\s\\S]{0,160}"
    return terms, params


def _match(column, i, term):
    return f"normalize({column}, NFKC) ILIKE %(like{i})s"


def _excerpt(column, terms):
    return "COALESCE(" + ",".join(f"knu_keyword_excerpt({column}, %(excerpt{i})s, %(term{i})s)" for i in range(len(terms))) + ",NULL)"


def _content_filters(params, *, content_type, department=None, category=None, time_scope, year,
                     departments=None, categories=None, grades=None, status="any", student_levels=None, enrollment_statuses=None):
    if content_type not in {"notice", "academic", "all"}:
        raise ValueError("잘못된 content_type입니다.")
    conditions = ["n.content_type IN ('notice','academic')",
                  "COALESCE(n.extra->>'retrieval_mode', '') <> 'curriculum_sql'",
                  "NOT COALESCE(n.extra ? 'curriculum', false)"]
    if content_type != "all":
        params["content_type"] = content_type
        conditions.append("n.content_type=%(content_type)s")
    if time_scope == "current":
        conditions.append("n.archived_at IS NULL")
    elif time_scope == "historical":
        conditions.append("n.archived_at IS NOT NULL")
    elif time_scope != "all":
        raise ValueError("잘못된 time_scope입니다.")
    selected_categories = categories or ([category] if category else [])
    if selected_categories:
        params["categories"] = selected_categories
        conditions.append("cat.name=ANY(%(categories)s)")
    selected_departments = department_match_names(departments or ([department] if department else []))
    if selected_departments:
        params["departments"] = selected_departments
        conditions.append("""(s.department=ANY(%(departments)s) OR s.department='공통' OR s.department IS NULL)
            AND (NOT EXISTS (SELECT 1 FROM notice_target t WHERE t.notice_id=n.content_id AND t.kind='department')
                 OR EXISTS (SELECT 1 FROM notice_target t WHERE t.notice_id=n.content_id AND t.kind='department' AND t.value=ANY(%(departments)s)))""")
    if grades:
        params["grades"] = [value for grade in grades for value in (f"{grade}학년", str(grade))]
        conditions.append("""(NOT EXISTS (SELECT 1 FROM notice_target t WHERE t.notice_id=n.content_id AND t.kind='grade')
            OR EXISTS (SELECT 1 FROM notice_target t WHERE t.notice_id=n.content_id AND t.kind='grade' AND t.value=ANY(%(grades)s)))""")
    from notice_metadata import audience_filters
    for kind, values in audience_filters(student_levels,enrollment_statuses):
        params[kind+'_values']=values
        conditions.append(f"""(NOT EXISTS (SELECT 1 FROM notice_target t WHERE t.notice_id=n.content_id AND t.kind='{kind}')
            OR EXISTS (SELECT 1 FROM notice_target t WHERE t.notice_id=n.content_id AND t.kind='{kind}' AND t.value=ANY(%({kind}_values)s)))""")
    if status != "any":
        condition, dates = notice_status_condition(status, notice_today())
        for index, value in enumerate(dates):
            params[f"application_date{index}"] = value
            condition = condition.replace("%s", f"%(application_date{index})s", 1)
        conditions.append(condition)
    if year is not None:
        if isinstance(year, bool) or not isinstance(year, int) or not 2000 <= year <= 2200:
            raise ValueError("연도는 2000–2200이어야 합니다.")
        params.update(start=date(year, 1, 1), end=date(year+1, 1, 1))
        conditions.append("n.posted_at >= %(start)s AND n.posted_at < %(end)s")
    return conditions
