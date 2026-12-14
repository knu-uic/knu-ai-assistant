"""Dense BGE-M3 embeddings using the bundled Python MLX runtime."""

import json
from functools import lru_cache
from pathlib import Path

import mlx.core as mx
import mlx.nn as nn
from langchain_core.embeddings import Embeddings
from tokenizers import Tokenizer

from embedding import managed_model
from retrieval._vendor.bge_mlx import Roberta
from retrieval.mlx_reranker import CACHE_LIMIT_BYTES, INFERENCE_LOCK


class DenseEncoder(nn.Module):
    def __init__(self, config: dict):
        super().__init__()
        self.roberta = Roberta(config)
        self.pad = config["pad_token_id"]

    def __call__(self, ids, attention):
        embeddings = self.roberta.embeddings
        positions = mx.cumsum(attention, axis=1) * attention + self.pad
        tokens = embeddings.word_embeddings(ids) + embeddings.position_embeddings(positions)
        tokens = embeddings.LayerNorm(tokens + embeddings.token_type_embeddings(mx.zeros_like(ids)))
        mask = mx.where(attention[:, None, None, :] > 0, 0.0, -10000.0).astype(tokens.dtype)
        for layer in self.roberta.encoder.layer:
            tokens = layer(tokens, mask)
        dense = tokens[:, 0].astype(mx.float32)
        return dense / mx.linalg.norm(dense, axis=1, keepdims=True)


@lru_cache(maxsize=1)
def _load(directory: Path):
    config = json.loads((directory / "config.json").read_text())
    if config["model_type"] != "xlm-roberta" or config["hidden_size"] != managed_model.DIMENSION:
        raise RuntimeError("지원하지 않는 BGE-M3 모델 구성입니다.")
    model = DenseEncoder(config)
    weights = mx.load(str(directory / "model.safetensors"))
    # The checkpoint also contains a pooler. BGE-M3 dense retrieval uses CLS directly.
    model.load_weights([
        (f"roberta.{name}", tensor) for name, tensor in weights.items()
        if not name.startswith("pooler.")
    ])
    model.eval()
    mx.eval(model.parameters())
    tokenizer = Tokenizer.from_file(str(directory / "tokenizer.json"))
    tokenizer.no_padding()
    tokenizer.no_truncation()
    return model, tokenizer


class ManagedMlxEmbeddings(Embeddings):
    def embed_documents(self, texts: list[str]) -> list[list[float]]:
        if not texts:
            return []
        directory = managed_model.installed_model()
        if directory is None:
            raise RuntimeError("KNU 임베딩 모델을 준비 중입니다. Server Manager에서 상태를 확인하세요.")
        with INFERENCE_LOCK, mx.stream(mx.gpu):
            model, tokenizer = _load(directory)
            encoded = [item.ids for item in tokenizer.encode_batch(texts)]
            if max(map(len, encoded)) > managed_model.MAX_TOKENS:
                raise ValueError(
                    "임베딩 입력 한도(8192 토큰)를 초과했습니다. 입력을 자동으로 자르지 않았습니다."
                )
            vectors = [None] * len(encoded)
            ordered = sorted(range(len(encoded)), key=lambda index: len(encoded[index]), reverse=True)
            previous = mx.set_cache_limit(CACHE_LIMIT_BYTES)
            try:
                offset = 0
                while offset < len(ordered):
                    width = len(encoded[ordered[offset]])
                    count = min(8, managed_model.MAX_TOKENS // width)
                    batch = ordered[offset:offset + count]
                    lengths = [len(encoded[index]) for index in batch]
                    ids = mx.array([
                        encoded[index] + [model.pad] * (width - length)
                        for index, length in zip(batch, lengths, strict=True)
                    ])
                    mask = mx.array([[1] * length + [0] * (width - length) for length in lengths])
                    output = model(ids, mask)
                    if not mx.all(mx.isfinite(output)).item():
                        raise RuntimeError("MLX 임베딩에서 유효하지 않은 값이 생성됐습니다.")
                    for index, vector in zip(batch, output.tolist(), strict=True):
                        vectors[index] = vector
                    offset += len(batch)
            finally:
                mx.synchronize()
                mx.clear_cache()
                mx.set_cache_limit(previous)
        return vectors

    def embed_query(self, text: str) -> list[float]:
        return self.embed_documents([text])[0]
