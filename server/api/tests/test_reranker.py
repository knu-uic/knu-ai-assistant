from retrieval import private_ai_core, rerank
from retrieval.reranker_runtime import _directory_bytes


def test_local_reranker_applies_sigmoid_once_to_raw_logits(monkeypatch):
    monkeypatch.delenv("KNU_PRIVATE_AI_CORE_SOCKET", raising=False)

    class FakeCrossEncoder:
        def predict(self, pairs, **kwargs):
            assert pairs == [("질문", "관련 문장"), ("질문", "무관 문장")]
            assert kwargs["activation_fn"](3.0) == 3.0
            return [6.0, -6.0]

    monkeypatch.setattr(
        rerank,
        "load_settings",
        lambda: {"reranker": {
            "enabled": True,
            "provider": "local",
            "model": "BAAI/bge-reranker-v2-m3",
            "max_length": 512,
        }},
    )
    monkeypatch.setattr(rerank, "_reranker_model", lambda *_args: FakeCrossEncoder())

    scores = rerank.rerank_scores("질문", ["관련 문장", "무관 문장"])

    assert scores[0] > 0.99
    assert scores[1] < 0.01


def test_swift_reranker_uses_existing_sigmoid(monkeypatch):
    monkeypatch.setattr(rerank, "rerank_logits", lambda *_args, **_kwargs: [0.0, 1.0])

    def load_python_model(*_args):
        raise AssertionError("Swift results should be used without loading Python MLX")

    monkeypatch.setattr(rerank, "_reranker_model", load_python_model)
    scores = rerank._rerank_local(
        "질문", ["문장 A", "문장 B"], model="BAAI/bge-reranker-v2-m3", max_length=512,
    )
    assert scores == [0.5, rerank._sigmoid(1.0)]


def test_missing_swift_socket_falls_back_to_local_model(monkeypatch, tmp_path):
    monkeypatch.setenv("KNU_PRIVATE_AI_CORE_SOCKET", str(tmp_path / "missing.sock"))

    class FakeCrossEncoder:
        def predict(self, pairs, **_kwargs):
            assert pairs == [("질문", "관련 문장")]
            return [2.0]

    monkeypatch.setattr(rerank, "_reranker_model", lambda *_args: FakeCrossEncoder())
    assert rerank._rerank_local(
        "질문", ["관련 문장"], model="BAAI/bge-reranker-v2-m3", max_length=512,
    ) == [rerank._sigmoid(2.0)]


def test_engine_response_cannot_reorder_candidates():
    import pytest

    with pytest.raises(ValueError, match="Unexpected engine candidate"):
        private_ai_core._validate_scores(
            [{"id": "1", "logit": 0.0}, {"id": "0", "logit": 2.0}], ["0", "1"],
        )


def test_engine_retries_only_the_rejected_pack(monkeypatch):
    attempts = []
    pack_identity = (7, 1024, 172)

    def prepare(role, *, replace_identity=None):
        attempts.append((role, replace_identity))
        return pack_identity

    def request(method, **data):
        assert method == "rerank" and data == {"query": "학사 일정"}
        if len(attempts) == 1:
            raise private_ai_core.InvalidPack("tampered model")
        return {"scores": []}

    monkeypatch.setattr(private_ai_core, "prepare_model", prepare)
    monkeypatch.setattr(private_ai_core, "_request", request)
    assert private_ai_core._model_request("reranker", "rerank", query="학사 일정") == {"scores": []}
    assert attempts == [("reranker", None), ("reranker", pack_identity)]


def test_reranker_cache_size_follows_shared_blob_symlinks(tmp_path):
    shared_blob = tmp_path / "shared-model.safetensors"
    shared_blob.write_bytes(b"x" * 2048)
    model_cache = tmp_path / "model-cache"
    model_cache.mkdir()
    (model_cache / "model.safetensors").symlink_to(shared_blob)

    assert _directory_bytes(model_cache) == 2048
