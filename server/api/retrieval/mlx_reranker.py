"""Original BGE v2-m3 weights on MLX; no Torch dependency or weight conversion."""
from __future__ import annotations

import json
import math
from pathlib import Path
from threading import RLock

import mlx.core as mx
from huggingface_hub import snapshot_download

from retrieval._vendor.bge_mlx import load

INFERENCE_LOCK = RLock()
CACHE_LIMIT_BYTES = 256 * 1024 * 1024


class MlxReranker:
    def __init__(self, model_name: str, *, max_length: int):
        if max_length < 1:
            raise ValueError("Reranker max_length must be positive.")
        path = Path(model_name)
        if not path.is_dir():
            path = Path(snapshot_download(model_name, local_files_only=True))
        config = json.loads((path / "config.json").read_text())
        if config.get("model_type") != "xlm-roberta" or config.get("architectures") != ["XLMRobertaForSequenceClassification"]:
            raise ValueError("The MLX reranker requires the BGE XLM-RoBERTa classification architecture.")
        # XLM-R reserves position ids through padding_idx; the last usable
        # real-token position is max_position_embeddings - 1.
        capacity = config["max_position_embeddings"] - config["pad_token_id"] - 1
        if max_length > capacity:
            raise ValueError(f"Reranker max_length exceeds model capacity ({capacity}).")
        self.pad_id = config["pad_token_id"]
        with INFERENCE_LOCK:
            self.model, self.tokenizer = load(path)
            self.tokenizer.enable_truncation(max_length=max_length)
            mx.eval(self.model.parameters())

    def predict(self, pairs, *, show_progress_bar=False, activation_fn=None, batch_size=4):
        """Return raw logits in input order, compatible with the existing caller."""
        if batch_size < 1:
            raise ValueError("Reranker batch_size must be positive.")
        if not pairs:
            return []
        scores = []
        with INFERENCE_LOCK:
            previous = mx.set_cache_limit(CACHE_LIMIT_BYTES)
            try:
                for start in range(0, len(pairs), batch_size):
                    encoded = self.tokenizer.encode_batch(pairs[start:start + batch_size])
                    length = max(len(item.ids) for item in encoded)
                    ids = mx.array([item.ids + [self.pad_id] * (length - len(item.ids)) for item in encoded])
                    attention = mx.array([[1] * len(item.ids) + [0] * (length - len(item.ids)) for item in encoded])
                    scores.extend(self.model(ids, attention).astype(mx.float32).tolist())
                if not all(math.isfinite(value) for value in scores):
                    raise RuntimeError("MLX reranker returned a non-finite score.")
            finally:
                mx.synchronize()
                mx.clear_cache()
                mx.set_cache_limit(previous)
        return activation_fn(scores) if activation_fn is not None else scores
