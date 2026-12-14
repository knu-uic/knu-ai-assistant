"""Lifecycle and client for the compiled Python MLX engine."""

from contextlib import ExitStack, contextmanager
import errno
import hashlib
import json
import logging
import math
import os
from pathlib import Path
import socket
import stat
import subprocess
import tempfile
import time
from uuid import uuid4

from langchain_core.embeddings import Embeddings

from api.runtime_settings import DEFAULT_RERANKER_MODEL
from process_lock import exclusive_file_lock

_LOGGER = logging.getLogger(__name__)
_MAX_REQUEST = 4 * 1024 * 1024
_MAX_RESPONSE = 4 * 1024 * 1024
_RERANKER_REVISION = "953dc6f6f85a1b2dbfca4c34a2796e7dde08d41e"
_MISSING = object()


class InvalidPack(ValueError):
    pass


def configured():
    binary = os.getenv("KNU_PRIVATE_AI_CORE_BINARY", "")
    root = os.getenv("KNU_PRIVATE_AI_CORE_ROOT", "")
    return os.path.isabs(binary) and os.path.isabs(root) and hasattr(socket, "AF_UNIX")


def _root():
    return Path(os.environ["KNU_PRIVATE_AI_CORE_ROOT"]).resolve()


def _private_directory(path):
    path.mkdir(mode=0o700, parents=True, exist_ok=True)
    info = path.lstat()
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid() or info.st_mode & 0o077:
        raise ValueError("Invalid AI Core data directory")
    return path


def _socket_path():
    identity = hashlib.sha256(os.fsencode(_root())).hexdigest()[:24]
    return Path(f"/tmp/knu-ai-{os.getuid()}-{identity}/core.sock")


def _key_file():
    configured_key = os.getenv("KNU_PRIVATE_AI_CORE_KEY_DIR")
    directory = _private_directory(Path(configured_key) if configured_key else _root())
    target = directory / "model.key"
    if not target.exists():
        with tempfile.NamedTemporaryFile(dir=directory) as key:
            key.write(os.urandom(32))
            key.flush()
            os.fsync(key.file.fileno())
            try:
                os.link(key.name, target)
            except FileExistsError:
                pass
    return target


def _child_arguments():
    return [os.environ["KNU_PRIVATE_AI_CORE_BINARY"], "--pack-root", _private_directory(_root()),
            "--key-file", _key_file()]


def _child_environment():
    # Do not pass the backend's API keys, database credentials, or Python paths.
    return {"PATH": "/usr/bin:/bin", "HOME": str(_root()), "TMPDIR": str(_root())}


@contextmanager
def supervise():
    if not configured():
        yield
        return
    child = None
    ownership = ExitStack()
    try:
        path = _socket_path()
        _private_directory(path.parent)
        import fcntl
        lock = ownership.enter_context((path.parent / ".owner").open("ab"))
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        if path.exists() and not stat.S_ISSOCK(path.lstat().st_mode):
            raise ValueError("Invalid AI Core socket")
        path.unlink(missing_ok=True)
        ownership.callback(path.unlink, missing_ok=True)
        child = subprocess.Popen(
            [*_child_arguments(), "--socket", path], env=_child_environment(),
            stdin=subprocess.PIPE, stdout=subprocess.DEVNULL,
        )
        for _ in range(60):
            if child.poll() is not None:
                raise ValueError("AI Core startup failed")
            try:
                result = _request("health", timeout=0.3)
                if not {"embed", "rerank", "order", "diversify"} <= set(result.get("capabilities", [])):
                    raise ValueError("Incompatible AI Core")
            except (OSError, ValueError):
                time.sleep(0.05)
            else:
                break
        else:
            raise ValueError("AI Core readiness timed out")
    except (OSError, ValueError) as exc:
        _LOGGER.warning("Private AI Core startup unavailable (%s).", type(exc).__name__)
        _stop(child)
        child = None
        ownership.close()
    try:
        yield
    finally:
        try:
            _stop(child)
        finally:
            ownership.close()


def _stop(child):
    if child is None:
        return
    child.stdin.close()
    try:
        child.wait(timeout=2)
    except subprocess.TimeoutExpired:
        child.kill()
        child.wait()


def _request(method, *, timeout=45, explicit_path=None, **content):
    path = explicit_path or _socket_path()
    request_id = uuid4().hex
    data = {"api_version": 1, "request_id": request_id, "method": method, **content}
    frame = json.dumps(data, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    if len(frame) > _MAX_REQUEST:
        raise ValueError("AI Core request exceeds limit")
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as connection:
        connection.settimeout(min(timeout, 0.3))
        connection.connect(os.fspath(path))
        connection.settimeout(timeout)
        connection.sendall(frame + b"\n")
        if explicit_path is not None:
            try:
                connection.shutdown(socket.SHUT_WR)
            except OSError as exc:
                if exc.errno != errno.ENOTCONN:
                    raise
        with connection.makefile("rb") as received:
            encoded = received.readline(_MAX_RESPONSE + 1)
    if len(encoded) > _MAX_RESPONSE or not encoded.endswith(b"\n"):
        raise ValueError("Incomplete engine response")
    result = json.loads(encoded)
    if (not isinstance(result, dict) or result.get("api_version") != 1
            or result.get("request_id") != request_id):
        raise ValueError("Invalid engine response")
    if result.get("error") == "model_pack_invalid":
        raise InvalidPack("Invalid model pack")
    if "error" in result:
        raise ValueError("Engine request failed")
    return result


def _pack_identity(path):
    try:
        info = path.stat()
        return info.st_ino, info.st_size, info.st_ctime_ns
    except FileNotFoundError:
        return _MISSING


def _prepare_pack(role, revision, source, *, replace_identity=None):
    directory = _private_directory(_root())
    target = directory / f"{role}-{revision}.pack"
    current = _pack_identity(target)
    if current is not _MISSING and current != replace_identity:
        return current
    with exclusive_file_lock(directory / f".{role}-prepare"):
        current = _pack_identity(target)
        if current is _MISSING or current == replace_identity:
            source = source()
            if source is None:
                raise ValueError("Model checkpoint is not available")
            subprocess.run(
                [*_child_arguments(), "--seal", role, "--source", source],
                env=_child_environment(), stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                check=True, timeout=180,
            )
        return _pack_identity(target)


def drop_reranker_pack():
    if configured():
        directory = _private_directory(_root())
        with exclusive_file_lock(directory / ".reranker-prepare"):
            (directory / f"reranker-{_RERANKER_REVISION}.pack").unlink(missing_ok=True)


def prepare_model(role, *, replace_identity=None):
    if not configured():
        return
    if role == "embedding":
        from embedding import managed_model
        return _prepare_pack(role, managed_model.REVISION, managed_model.installed_model,
                             replace_identity=replace_identity)
    if role == "reranker":
        from retrieval.reranker_runtime import local_model_path
        return _prepare_pack(role, _RERANKER_REVISION, lambda: local_model_path(DEFAULT_RERANKER_MODEL),
                             replace_identity=replace_identity)
    raise ValueError("Unsupported model role")


def _model_request(role, method, **content):
    identity = prepare_model(role)
    try:
        return _request(method, **content)
    except InvalidPack:
        prepare_model(role, replace_identity=identity)
        return _request(method, **content)


def embed_documents(texts):
    from embedding import managed_model

    if not texts:
        return []
    if not configured():
        return None
    try:
        vectors = []
        for offset in range(0, len(texts), 16):
            batch = texts[offset:offset + 16]
            response = _model_request("embedding", "embed", texts=batch)
            rows = response.get("vectors")
            if (response.get("dimension") != managed_model.DIMENSION
                    or not isinstance(rows, list) or len(rows) != len(batch)
                    or any(not isinstance(row, list) or len(row) != managed_model.DIMENSION
                           or not all(type(value) in (int, float) and math.isfinite(value) for value in row)
                           for row in rows)):
                raise ValueError("Invalid engine vectors")
            vectors.extend(rows)
        return vectors
    except (OSError, OverflowError, ValueError, subprocess.SubprocessError) as exc:
        _LOGGER.warning("Private AI Core embedding unavailable (%s).", type(exc).__name__)
        return None


class CompiledEmbeddings(Embeddings):
    def embed_documents(self, texts):
        vectors = embed_documents(texts)
        if vectors is not None:
            return vectors
        try:
            from embedding.mlx_bge import ManagedMlxEmbeddings
        except ModuleNotFoundError as exc:
            if exc.name != "embedding.mlx_bge":
                raise
            raise RuntimeError("KNU 임베딩 엔진을 사용할 수 없습니다.") from exc
        return ManagedMlxEmbeddings().embed_documents(texts)

    def embed_query(self, text):
        return self.embed_documents([text])[0]


def rerank_logits(query, passages, *, model, max_length):
    legacy_path = os.getenv("KNU_PRIVATE_AI_CORE_SOCKET", "")
    if model != DEFAULT_RERANKER_MODEL or not (configured() or os.path.isabs(legacy_path)):
        return None
    ids = [str(index) for index in range(len(passages))]
    try:
        scores = []
        for offset in range(0, len(ids), 100):
            batch = ids[offset:offset + 100]
            candidates = [{"id": candidate, "text": passages[int(candidate)]} for candidate in batch]
            request = dict(query=query, max_length=max_length, candidates=candidates)
            result = (_model_request("reranker", "rerank", **request) if configured()
                      else _request("rerank", explicit_path=legacy_path, **request))
            scores.extend(_validate_scores(result.get("scores"), batch))
        return scores
    except (OSError, OverflowError, ValueError, subprocess.SubprocessError) as exc:
        _LOGGER.warning("Private AI Core reranking unavailable (%s).", type(exc).__name__)
        return None


def order_rows(method, rows, **options):
    if not configured():
        return None
    fields = ("content_id", "rerank_score", "chunk_direct_match_count",
              "location_tier", "title_match_count")
    inputs = [{key: row.get(key, 0) for key in fields} for row in rows]
    try:
        order = _request(method, rows=inputs, **options).get("order")
        if (not isinstance(order, list) or any(type(index) is not int for index in order)
                or sorted(order) != list(range(len(rows)))):
            raise ValueError("Invalid engine ordering")
        return [rows[index] for index in order]
    except (OSError, OverflowError, ValueError) as exc:
        _LOGGER.warning("Private AI Core candidate ordering unavailable (%s).", type(exc).__name__)
        return None


def _validate_scores(scores: object, ids: list[str]) -> list[float]:
    if not isinstance(scores, list) or len(scores) != len(ids):
        raise ValueError("Unexpected engine score count")
    logits = []
    for score, candidate in zip(scores, ids, strict=True):
        if not isinstance(score, dict) or score.get("id") != candidate:
            raise ValueError("Unexpected engine candidate")
        logit = score.get("logit")
        if type(logit) not in (int, float) or not math.isfinite(logit):
            raise ValueError("Invalid engine logit")
        logits.append(float(logit))
    return logits
