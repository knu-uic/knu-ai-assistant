"""Platform routing and failure guards must work without importing a GPU engine."""
import importlib.util
import sys
from pathlib import Path
from types import SimpleNamespace
import pytest

spec=importlib.util.spec_from_file_location('backend_under_test',Path(__file__).parents[1]/'parsers/mineru_runtime.py')
runtime=importlib.util.module_from_spec(spec);spec.loader.exec_module(runtime)


@pytest.mark.parametrize('system,machine,expected',[
    ('Darwin','arm64','mlx'),('Darwin','aarch64','mlx'),('Darwin','x86_64','transformers'),
    ('Linux','aarch64','transformers'),('Linux','x86_64','transformers'),('Windows','AMD64','transformers')])
def test_only_apple_silicon_selects_mlx(system,machine,expected):
    assert runtime.backend(system,machine)==expected


def test_missing_mlx_does_not_silently_switch_mac_to_torch(monkeypatch):
    monkeypatch.delenv('PDF_MINERU_PYTHON',raising=False)
    monkeypatch.setattr(runtime,'backend',lambda:'mlx')
    monkeypatch.setattr(runtime.importlib.util,'find_spec',lambda name:None if name=='mlx_vlm' else object())
    assert not runtime.supported()
    with pytest.raises(RuntimeError,match='런타임'):
        runtime._extract_local(SimpleNamespace(width=10,height=10))
    monkeypatch.setattr(runtime,'backend',lambda:'transformers')
    assert runtime.supported()


def test_apple_silicon_does_not_require_torch_but_other_backends_do(monkeypatch):
    monkeypatch.delenv('PDF_MINERU_PYTHON',raising=False)
    monkeypatch.setattr(runtime.importlib.util,'find_spec',lambda name:None if name in {'torch','torchvision'} else object())
    monkeypatch.setattr(runtime,'backend',lambda:'mlx')
    assert runtime.supported()
    monkeypatch.setattr(runtime,'backend',lambda:'transformers')
    assert not runtime.supported()


@pytest.mark.parametrize('selected',['mlx','transformers'])
def test_shared_entry_routes_full_and_layout_requests(monkeypatch,selected):
    monkeypatch.setattr(runtime,'supported',lambda:True)
    monkeypatch.setattr(runtime,'backend',lambda:selected)
    monkeypatch.setattr(runtime,'_extract_mlx',lambda image,**kw:('mlx',kw['layout_only']))
    monkeypatch.setattr(runtime,'_extract_torch',lambda image,**kw:('transformers',kw['layout_only']))
    for layout_only in [False,True]:
        assert runtime._extract_local(SimpleNamespace(width=10,height=10),layout_only=layout_only)==(selected,layout_only)


def test_mlx_guard_preserves_eos_timeout_and_prose_loop_detection(monkeypatch):
    monkeypatch.setattr(runtime,'monotonic',lambda:10)
    make=lambda deadline,decode:runtime._MlxGenerationGuard(lambda token:token==0,decode,deadline)
    eos=make(5,lambda _: 'word')
    assert eos(0) and eos.reason is None
    timeout=make(5,lambda _: 'word')
    assert timeout(1) and timeout.reason=='timeout'
    loop=make(20,lambda _: 'repeat')
    for _ in range(63):assert not loop(1)
    assert loop(1) and loop.reason=='repetition'
    table=make(20,lambda _: '<td></td>')
    for _ in range(128):assert not table(1)


def test_scan_ocr_does_not_initialize_the_unused_native_layout_engine(monkeypatch):
    pymupdf=pytest.importorskip('pymupdf')
    source=Path(runtime.__file__).with_name('pdf_engine.py')
    spec=importlib.util.spec_from_file_location('pdf_under_test',source)
    pdf=importlib.util.module_from_spec(spec);spec.loader.exec_module(pdf)
    monkeypatch.setitem(sys.modules,'pymupdf4llm',None)
    monkeypatch.setitem(sys.modules,'onnxruntime',None)
    monkeypatch.setattr(pdf,'_extract_mineru_page',lambda *_a,**_k:{'route':'ocr'})
    with pymupdf.open() as document:
        document.new_page().insert_text((20,20),'source')
        assert pdf.extract_page(document,0,force_ocr=True)=={'route':'ocr'}
