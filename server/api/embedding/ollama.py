"""Ollama embeddings that reject oversized inputs instead of truncating them."""
from urllib.parse import urlsplit, urlunsplit

import httpx
from langchain_core.embeddings import Embeddings


class OllamaEmbeddings(Embeddings):
    def __init__(self, model, base_url, api_key, dimension):
        parsed = urlsplit(base_url or "http://127.0.0.1:11434/v1")
        path = parsed.path.rstrip("/")
        if path.endswith("/v1"):
            path = path[:-3]
        self.url = urlunsplit((parsed.scheme, parsed.netloc, path + "/api/embed", "", ""))
        self.model = model
        self.headers = {"Authorization": f"Bearer {api_key}"} if api_key else {}
        self.dimension = dimension

    def embed_documents(self, texts):
        if not texts:
            return []
        response = httpx.post(self.url, headers=self.headers, timeout=120,
                              json={"model": self.model, "input": texts, "truncate": False})
        detail = response.text.lower() if response.is_error else ""
        input_limit = "context length" in detail or (
            "input" in detail and "too large to process" in detail
            and "batch size" in detail
        )
        if response.status_code in {400, 413} and input_limit:
            raise ValueError(
                "임베딩 모델 또는 실행 엔진의 입력 한도를 초과했습니다. 검색 입력을 "
                "생략하거나 자동으로 잘라 임베딩하지 않았습니다."
            )
        response.raise_for_status()
        vectors = response.json().get("embeddings")
        if not isinstance(vectors, list) or len(vectors) != len(texts):
            raise RuntimeError("임베딩 응답 개수가 입력 청크 개수와 다릅니다.")
        if any(not isinstance(v, list) or len(v) != self.dimension for v in vectors):
            raise RuntimeError("선택한 출력 차원과 실제 임베딩 차원이 다릅니다.")
        return vectors

    def embed_query(self, text):
        return self.embed_documents([text])[0]
