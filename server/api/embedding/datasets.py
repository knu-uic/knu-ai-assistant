"""Persistent registry for independently retained embedding datasets."""
from __future__ import annotations

from api.runtime_settings import load_settings, save_settings
from db.pool import sync_pool
from embedding import managed_model
from psycopg import sql


def dataset_key(value: dict) -> tuple[str, str, int, str, int, int]:
    return (
        str(value["provider"]),
        str(value["model"]),
        int(value["dimension"]),
        str(value.get("base_url") or "").rstrip("/"),
        int(value.get("chunk_size", 280)),
        int(value.get("chunk_overlap", 80)),
    )


def ensure_dataset(value: dict, *, status: str = "stale") -> int:
    provider, model, dimension, base_url, chunk_size, chunk_overlap = dataset_key(value)
    with sync_pool.connection() as conn:
        row = conn.execute(
            """
            INSERT INTO embedding_dataset(
                provider, model, dimension, base_url, chunk_size, chunk_overlap, status
            )
            VALUES (%s, %s, %s, %s, %s, %s, %s)
            ON CONFLICT(provider, model, dimension, base_url, chunk_size, chunk_overlap) DO UPDATE
            SET updated_at = now()
            RETURNING embedding_dataset_id
            """,
            (provider, model, dimension, base_url, chunk_size, chunk_overlap, status),
        ).fetchone()
        conn.commit()
    return int(row[0])


def find_dataset(value: dict) -> dict | None:
    provider, model, dimension, base_url, chunk_size, chunk_overlap = dataset_key(value)
    with sync_pool.connection() as conn:
        row = conn.execute(
            """
            SELECT embedding_dataset_id, provider, model, dimension, base_url, chunk_size, chunk_overlap, status,
                   completed_notices, total_notices, total_chunks, error,
                   completed_at, last_synced_at
            FROM embedding_dataset
            WHERE provider=%s AND model=%s AND dimension=%s AND base_url=%s
              AND chunk_size=%s AND chunk_overlap=%s
            """,
            (provider, model, dimension, base_url, chunk_size, chunk_overlap),
        ).fetchone()
    if not row:
        return None
    keys = (
        "id", "provider", "model", "dimension", "base_url", "chunk_size", "chunk_overlap", "status",
        "completed_notices", "total_notices", "total_chunks", "error",
        "completed_at", "last_synced_at",
    )
    return dict(zip(keys, row))


def get_dataset(dataset_id: int) -> dict | None:
    with sync_pool.connection() as conn:
        row = conn.execute(
            """
            SELECT embedding_dataset_id, provider, model, dimension, base_url, chunk_size, chunk_overlap, status,
                   completed_notices, total_notices, total_chunks, error,
                   completed_at, last_synced_at
            FROM embedding_dataset WHERE embedding_dataset_id=%s
            """,
            (dataset_id,),
        ).fetchone()
    if not row:
        return None
    keys = (
        "id", "provider", "model", "dimension", "base_url", "chunk_size", "chunk_overlap", "status",
        "completed_notices", "total_notices", "total_chunks", "error",
        "completed_at", "last_synced_at",
    )
    return dict(zip(keys, row))


def active_dataset_id() -> int:
    active = load_settings()["embedding"]
    existing = find_dataset(active)
    return int(existing["id"]) if existing else ensure_dataset(active, status="ready")


def record_incremental_completion(conn, dataset_id: int) -> None:
    """Record completion alongside an individual save/retry; bulk builds own state.

    An attempt is complete only when every retained vector/search input in the
    dataset succeeded. Keep this update in the same transaction as the vectors.
    """
    # Serialize metadata snapshots for concurrent saves of different notices.
    # A separate statement takes a fresh READ COMMITTED snapshot after waiting.
    # NO KEY UPDATE lets other transactions insert chunks referencing this row
    # while serializing completion accounting; the dataset primary key is stable.
    conn.execute('SELECT 1 FROM embedding_dataset WHERE embedding_dataset_id=%s FOR NO KEY UPDATE', (dataset_id,))
    conn.execute(
        """
        WITH progress AS (
            SELECT count(*)::int AS chunks, count(DISTINCT content_id)::int AS notices,
                   COALESCE(bool_or(embedding IS NULL), false) AS missing_vector
            FROM content_chunk WHERE embedding_dataset_id=%s
        ), outcome AS (
            SELECT p.*, p.missing_vector OR EXISTS (
                SELECT 1 FROM content_chunk_search
                WHERE embedding_dataset_id=%s AND (error IS NOT NULL OR embedding IS NULL)
            ) AS failed FROM progress p
        )
        UPDATE embedding_dataset d
        SET status=CASE WHEN o.failed THEN 'failed' ELSE 'ready' END,
            completed_notices=o.notices, total_notices=o.notices, total_chunks=o.chunks,
            completed_at=CASE WHEN o.failed THEN NULL ELSE now() END,
            last_synced_at=now(), updated_at=now(),
            error=CASE WHEN o.failed
                THEN '일부 검색 입력 임베딩 실패. 원문과 성공 벡터는 보존되었습니다.'
                ELSE NULL END
        FROM outcome o
        WHERE d.embedding_dataset_id=%s AND d.status<>'building'
        """,
        (dataset_id, dataset_id, dataset_id),
    )


def activate_dataset(dataset_id: int, *, api_key: str = "") -> dict:
    dataset = get_dataset(dataset_id)
    if not dataset:
        raise ValueError("임베딩 데이터셋을 찾을 수 없습니다.")
    if dataset["status"] != "ready" or dataset["completed_at"] is None:
        raise ValueError("완료된 임베딩 데이터셋만 사용할 수 있습니다.")
    if dataset["provider"] == managed_model.PROVIDER and (
        not managed_model.supported() or dataset["model"] != managed_model.MODEL
        or managed_model.installed_model() is None
    ):
        raise ValueError("이 데이터셋의 KNU 임베딩 모델 준비를 먼저 완료하세요.")
    settings = load_settings()
    previous = settings["embedding"]
    settings["embedding"] = {
        "provider": dataset["provider"],
        "model": dataset["model"],
        "dimension": dataset["dimension"],
        "base_url": dataset["base_url"],
        "chunk_size": dataset["chunk_size"],
        "chunk_overlap": dataset["chunk_overlap"],
        "api_key": api_key or (
            previous.get("api_key", "")
            if previous.get("provider") == dataset["provider"] else ""
        ),
    }
    save_settings(settings)
    return dataset


def list_datasets() -> list[dict]:
    active = load_settings()["embedding"]
    active_key = dataset_key(active)
    with sync_pool.connection() as conn:
        rows = conn.execute(
            """
            SELECT ed.embedding_dataset_id, ed.provider, ed.model, ed.dimension, ed.base_url,
                   ed.chunk_size, ed.chunk_overlap,
                   ed.status, ed.completed_notices, ed.total_notices,
                   count(nc.chunk_id)::int AS actual_chunks,
                   (COALESCE(sum(pg_column_size(nc)), 0)::bigint
                    + COALESCE((SELECT sum(pg_column_size(cs)) FROM content_chunk_search cs WHERE cs.embedding_dataset_id=ed.embedding_dataset_id),0)::bigint
                    + COALESCE(pg_relation_size(to_regclass('idx_chunk_search_dataset_' || ed.embedding_dataset_id || '_hnsw')),0)
                    + COALESCE(pg_relation_size(to_regclass(
                        'idx_notice_chunk_dataset_' || ed.embedding_dataset_id || '_hnsw'
                      )), 0))::bigint AS bytes,
                   ed.error, ed.created_at, ed.completed_at, ed.last_synced_at
            FROM embedding_dataset ed
            LEFT JOIN content_chunk nc ON nc.embedding_dataset_id=ed.embedding_dataset_id
            GROUP BY ed.embedding_dataset_id
            ORDER BY ed.created_at, ed.embedding_dataset_id
            """
        ).fetchall()
    keys = (
        "id", "provider", "model", "dimension", "base_url", "chunk_size", "chunk_overlap", "status",
        "completed_notices", "total_notices", "total_chunks", "bytes",
        "error", "created_at", "completed_at", "last_synced_at",
    )
    result = []
    for row in rows:
        item = dict(zip(keys, row))
        if item["status"] == "ready" and item["completed_at"] is None:
            item["status"] = "stale"
        item["active"] = dataset_key(item) == active_key
        item["search_mode"] = "hnsw" if int(item["dimension"]) <= 2000 else "exact"
        result.append(item)
    return result


def mark_other_datasets_stale(active_id: int) -> None:
    with sync_pool.connection() as conn:
        conn.execute(
            """
            UPDATE embedding_dataset
            SET status='stale', updated_at=now()
            WHERE embedding_dataset_id<>%s AND status='ready'
            """,
            (active_id,),
        )
        conn.commit()


def delete_dataset(dataset_id: int) -> int:
    if dataset_id == active_dataset_id():
        raise ValueError("현재 사용 중인 임베딩 데이터셋은 삭제할 수 없습니다.")
    with sync_pool.connection() as conn:
        row = conn.execute(
            "SELECT status FROM embedding_dataset WHERE embedding_dataset_id=%s", (dataset_id,)
        ).fetchone()
        if not row:
            raise ValueError("임베딩 데이터셋을 찾을 수 없습니다.")
        if row[0] == "building":
            raise ValueError("생성 중인 데이터셋은 삭제할 수 없습니다.")
        count = conn.execute(
            "SELECT count(*) FROM content_chunk WHERE embedding_dataset_id=%s",
            (dataset_id,),
        ).fetchone()[0]
        conn.execute(
            sql.SQL("DROP INDEX IF EXISTS {}").format(
                sql.Identifier(f"idx_notice_chunk_dataset_{dataset_id}_hnsw")
            )
        )
        conn.execute(sql.SQL("DROP INDEX IF EXISTS {}").format(
            sql.Identifier(f"idx_chunk_search_dataset_{dataset_id}_hnsw")))
        conn.execute("DELETE FROM embedding_dataset WHERE embedding_dataset_id=%s", (dataset_id,))
        conn.commit()
    return int(count)


def ensure_search_index(dataset_id: int, dimension: int) -> str:
    if dimension > 2000:
        return "exact"
    index_name = f"idx_notice_chunk_dataset_{dataset_id}_hnsw"
    with sync_pool.connection() as conn:
        conn.execute(
            sql.SQL(
                "CREATE INDEX IF NOT EXISTS {} ON content_chunk USING hnsw "
                "((embedding::vector({})) vector_cosine_ops) "
                "WHERE embedding_dataset_id = {}"
            ).format(
                sql.Identifier(index_name),
                sql.SQL(str(dimension)),
                sql.SQL(str(dataset_id)),
            )
        )
        conn.execute(sql.SQL("CREATE INDEX IF NOT EXISTS {} ON content_chunk_search USING hnsw "
            "((embedding::vector({})) vector_cosine_ops) WHERE embedding_dataset_id = {}").format(
            sql.Identifier(f"idx_chunk_search_dataset_{dataset_id}_hnsw"),
            sql.SQL(str(dimension)),sql.SQL(str(dataset_id))))
        conn.commit()
    return "hnsw"
