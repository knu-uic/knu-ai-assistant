"""Select local inference by Python's OS/architecture, without eager GPU imports."""
from __future__ import annotations

import gc
import platform
import sys


def backend(system=None, machine=None):
    system = platform.system() if system is None else system
    machine = platform.machine() if machine is None else machine
    return "mlx" if system == "Darwin" and machine.lower() in {"arm64", "aarch64"} else "transformers"


def load_reranker(model_name: str, max_length: int):
    if backend() == "mlx":
        from retrieval.mlx_reranker import MlxReranker

        return MlxReranker(model_name, max_length=max_length)
    from sentence_transformers import CrossEncoder

    return CrossEncoder(model_name, max_length=max_length, local_files_only=True)


def check_runtime():
    """Installer check without loading or downloading a model checkpoint."""
    if backend() == "mlx":
        from retrieval.private_ai_core import configured
        if configured():
            return {"backend": "mlx-private-core"}
        from retrieval.mlx_reranker import MlxReranker
    else:
        from sentence_transformers import CrossEncoder
    return {"backend": backend()}


def release_memory():
    # Never import an unused inference engine just to empty its cache.
    module = sys.modules.get("retrieval.mlx_reranker")
    if module is not None:
        with module.INFERENCE_LOCK:
            gc.collect()
            module.mx.clear_cache()
