"""No GPU imports at discovery time; only the chosen platform backend loads."""
import sys
from types import SimpleNamespace
import pytest
from retrieval import local_reranker


@pytest.mark.parametrize('system,machine,expected',[
    ('Darwin','arm64','mlx'),('Darwin','aarch64','mlx'),('Darwin','x86_64','transformers'),
    ('Linux','aarch64','transformers'),('Linux','x86_64','transformers'),('Windows','AMD64','transformers')])
def test_reranker_backend(system,machine,expected):
    assert local_reranker.backend(system,machine)==expected


@pytest.mark.parametrize('backend',['mlx','transformers'])
def test_factory_loads_only_selected_backend(monkeypatch,backend):
    calls=[]
    def mlx(name,**kwargs):calls.append(('mlx',name,kwargs));return 'mlx-model'
    def torch(name,**kwargs):calls.append(('transformers',name,kwargs));return 'torch-model'
    monkeypatch.setattr(local_reranker,'backend',lambda:backend)
    monkeypatch.setitem(sys.modules,'retrieval.mlx_reranker',SimpleNamespace(MlxReranker=mlx) if backend=='mlx' else None)
    monkeypatch.setitem(sys.modules,'sentence_transformers',SimpleNamespace(CrossEncoder=torch) if backend=='transformers' else None)
    assert local_reranker.load_reranker('cached-model',256)==('mlx-model' if backend=='mlx' else 'torch-model')
    assert calls==[(backend,'cached-model',{'max_length':256} if backend=='mlx' else {'max_length':256,'local_files_only':True})]


def test_mlx_failure_is_not_silently_sent_to_torch(monkeypatch):
    monkeypatch.setattr(local_reranker,'backend',lambda:'mlx')
    monkeypatch.setitem(sys.modules,'retrieval.mlx_reranker',None)
    monkeypatch.setitem(sys.modules,'sentence_transformers',SimpleNamespace(CrossEncoder=lambda *_a,**_kw:pytest.fail('Unexpected Torch fallback')))
    with pytest.raises(ModuleNotFoundError):local_reranker.load_reranker('cached-model',512)
