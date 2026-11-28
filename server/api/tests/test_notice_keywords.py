import asyncio
import re

import pytest

from db.keyword_search import normalize_keywords, keyword_pattern


@pytest.mark.parametrize('text', ['51038', '510380', '151038', '정류장 51038 승차'])
def test_numbers_are_literal_substring_searches(text):
    assert re.search(keyword_pattern('51038'), text)


def test_keywords_normalize_and_deduplicate_without_splitting_phrases():
    assert normalize_keywords([' 첫마을 3단지 ', 'ABC', 'abc', '５１０３８']) == ['첫마을 3단지', 'ABC', '51038']


@pytest.mark.parametrize('values', [[], [''], ['\x00'], ['a'] * 9, [12], ['a' * 81], '51038'])
def test_invalid_keywords_are_rejected(values):
    with pytest.raises(ValueError):
        normalize_keywords(values)


def test_punctuation_is_literal_not_a_regex_operator():
    assert re.search(keyword_pattern('C++'), 'C++ 신청')
    assert not re.search(keyword_pattern('C++'), 'CCCC 신청')


def test_unified_search_replaces_keyword_tools_in_answer_model_catalog():
    from interfaces.http.client.chat import _tool_catalog
    definitions, allowed = asyncio.run(_tool_catalog())
    assert {'knu_documents_search', 'documents_read'} <= set(allowed)
    assert not {'knu_search_notice_keywords', 'knu_search_notice_keyword_chunks'} & set(allowed)
    candidate = next(t for t in definitions if t['name'] == 'knu_documents_search')
    selected = candidate['parameters']['properties']
    assert selected['keywords']['type'] == 'array' and 'limit' in selected
