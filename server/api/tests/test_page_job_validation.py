"""A page's one correction must not become six generations in the queue."""
from contextlib import contextmanager
from pathlib import Path
import sys
import threading

import pymupdf
import pytest

from db import document_jobs as jobs
from workers import document_analysis as worker


def setup_page(monkeypatch, tmp_path):
    path = tmp_path / 'view.pdf'
    with pymupdf.open() as pdf:
        page = pdf.new_page(width=300, height=400)
        page.insert_text((20, 40), 'Original source text to test invalid output policy')
        pdf.save(path)
    job = {'lease_token':'lease','state':'processing','analysis_identity':jobs.analysis_identity(),
           'phase':'pages','unit_count':1,'next_unit':1,'filename':'notice.pdf','source_data':path.read_bytes(),
           'source_sha256':'a'*64,'figure_count':0}
    monkeypatch.setattr(jobs,'load',lambda _:job)
    monkeypatch.setattr(jobs,'stage_view',lambda *_:path)
    monkeypatch.setattr(jobs,'save_page',lambda *_:pytest.fail('Failed extraction must not enter a checkpoint'))


def test_incomplete_ocr_is_not_retried_as_generation(monkeypatch,tmp_path):
    setup_page(monkeypatch,tmp_path)
    from extractors import pdf_document
    monkeypatch.setattr(pdf_document,'read_page',lambda *a,**k:{'status':'failed','errors':['incomplete OCR']})
    with pytest.raises(RuntimeError) as error:worker.run_step('job','lease',assets_root=tmp_path)
    assert error.value.retryable is False


def test_transport_exception_reaches_existing_queue_policy(monkeypatch,tmp_path):
    setup_page(monkeypatch,tmp_path)
    from extractors import pdf_document
    def timeout(*a,**k):raise TimeoutError('Transport timeout')
    monkeypatch.setattr(pdf_document,'read_page',timeout)
    with pytest.raises(TimeoutError):worker.run_step('job','lease',assets_root=tmp_path)


def test_worker_entrypoint_preserves_nonretryable_failure(monkeypatch):
    monkeypatch.setattr(sys,'argv',['worker','job','lease'])
    class NoWatcher:
        def __init__(self,*_args,**_kwargs):pass
        def start(self):pass
    monkeypatch.setattr(threading,'Thread',NoWatcher)
    error = RuntimeError('Invalid output after one correction')
    error.retryable = False
    def fail_step(*_):raise error
    monkeypatch.setattr(worker,'run_step',fail_step)
    recorded=[]
    monkeypatch.setattr(jobs,'fail',lambda *args,**kwargs:recorded.append((args,kwargs)))
    with pytest.raises(RuntimeError):worker.main()
    assert recorded[0][1]=={'retryable':False}


@pytest.mark.parametrize('retryable',[True,False])
def test_failure_sql_uses_terminal_flag_without_changing_pause_policy(monkeypatch,retryable):
    updates=[]
    class Cursor:
        def fetchone(self):return (1,)
    class Conn:
        def execute(self,query,args):
            if query.lstrip().startswith('UPDATE'):updates.append((query,args))
            return Cursor()
    class Pool:
        @contextmanager
        def connection(self):yield Conn()
    monkeypatch.setattr(jobs,'sync_pool',Pool())
    jobs.fail('job','lease','invalid',retryable=retryable)
    assert updates[0][1][0] is (not retryable)
    assert "state='paused' THEN 'paused'" in updates[0][0]
