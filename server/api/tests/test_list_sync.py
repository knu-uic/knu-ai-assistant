from types import SimpleNamespace
import pytest
from pipelines import list_sync


def test_scope_selection_is_explicit_and_rejects_other_kind(monkeypatch):
    notice=SimpleNamespace(KIND='notice',SOURCE_CODE='notice')
    academic=SimpleNamespace(KIND='academic',SOURCE_CODE='academic')
    monkeypatch.setattr(list_sync,'CRAWLERS',[notice,academic])
    assert list_sync.select_sources('notice')==[notice]
    assert list_sync.select_sources('academic',['academic'])==[academic]
    with pytest.raises(ValueError):list_sync.select_sources('notice',['academic'])


def test_head_uses_one_http_response_for_pagination_and_records():
    from bs4 import BeautifulSoup
    from crawlers.methods.board_notice import BoardNoticeCrawler
    crawler=object.__new__(BoardNoticeCrawler)
    crawler.config=SimpleNamespace(list_url_template='https://example.test/list?page={page}',list_url=None,pages=1)
    crawler.BASE_URL='https://example.test';crawler.SOURCE_CODE='notice'
    calls=[]
    def fetch(url):
        calls.append(url)
        return BeautifulSoup('<span class="_totPage">4</span><table><tr><td>1</td><td class="td-subject"><a href="/post/1">실제 목록 행</a></td></tr></table>','html.parser')
    crawler._fetch_html=fetch
    pages,records=crawler.collect_list_head()
    assert pages==4 and records[0]['title']=='실제 목록 행'
    assert calls==['https://example.test/list?page=1']
