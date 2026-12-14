import re
from typing import Any
from api.runtime_settings import load_settings
from model import get_embeddings, local_inference_slot
from extractors.atomic_blocks import atomic_ranges, chunk_ranges


# Server Manager 설정이 없을 때 사용하는 기본값. 실제 실행값은
# runtime_settings.embedding의 chunk_size/chunk_overlap에서 읽는다.
CHUNK_SIZE = 280
CHUNK_OVERLAP = 80


def _chart_context_prefix(spans: list[dict], chunk: str) -> str:
    """Attach source captions and surrounding context to a complete chart."""
    contexts = {}
    for span in spans:
        context = span.get("chart_context") or {}
        # Native HWP retains the complete chart along with its nearby source context.
        context = context.get("chartContext") or context
        if context.get("id"):
            contexts.setdefault(context["id"], context)
    parts = []
    for identity, context in contexts.items():
        lines = []
        metadata = str(context.get("metadataText") or "")
        if metadata and metadata not in chunk:
            lines.append(metadata)
        for key, label in [("before", "앞 원문"), ("after", "뒤 원문")]:
            text = str((context.get(key) or {}).get("text") or "")
            if text and text not in chunk:
                lines.append(f"[{label}] {text}")
        for caption in context.get("captions") or []:
            text = str(caption.get("text") or "")
            if text and text not in chunk:
                lines.append(f"[차트 캡션 원문] {text}")
        if lines:
            parts.append(f"[차트 원문 문맥 · {identity}]\n" + "\n".join(lines) + "\n")
    return "".join(parts)


def chunk_text(content: str, chunk_size: int = CHUNK_SIZE, overlap: int = CHUNK_OVERLAP) -> list[str]:
    """Split prose while keeping each table and figure intact, even above size."""
    if not content:
        return []

    content = content.strip()

    if not content:
        return []
    if chunk_size < 1 or overlap < 0 or overlap >= chunk_size:
        raise ValueError("청크 크기는 양수이고 overlap은 청크 크기보다 작아야 합니다.")
    chunks: list[str] = []
    protected = atomic_ranges(content)
    for start, end in chunk_ranges(content, chunk_size, overlap, protected=protected):
        chunk = content[start:end]
        chunks.append(chunk)
    return chunks


def embed_chunks(content: str) -> list[tuple[int, str, list[float]]]:
    """content를 청크로 쪼개고 각 청크 임베딩까지 계산해서 반환.

    반환: [(chunk_idx, chunk_content, embedding_vector), ...]
    """
    settings = load_settings().get("embedding", {})
    chunks = chunk_text(
        content,
        chunk_size=int(settings.get("chunk_size", CHUNK_SIZE)),
        overlap=int(settings.get("chunk_overlap", CHUNK_OVERLAP)),
    )
    if not chunks:
        return []
    embedder = get_embeddings()
    provider = str(load_settings().get("embedding", {}).get("provider") or "")
    with local_inference_slot(provider):
        vectors = embedder.embed_documents(chunks)

    return [
        (i, c, v)
        for i, (c, v) in enumerate(zip(chunks, vectors))
    ]


def prepare_document_chunks(
    title: str,
    body_content: str | dict,
    attachment_contents: list[dict] | None = None,
    *,
    chunk_size: int = CHUNK_SIZE,
    chunk_overlap: int = CHUNK_OVERLAP,
    include_provenance: bool = False,
    paragraph_min_chars: int | None = None,
) -> list[tuple[int, str, str, str | None]]:
    """Prepare body and attachment inputs. None uses legacy windows; 0 keeps paragraphs separate."""

    if include_provenance or paragraph_min_chars is not None:
        return _prepare_source_chunks(title, body_content, attachment_contents or [], chunk_size, chunk_overlap,
                                      paragraph_min_chars)
    attachment_contents = attachment_contents or []

    title = (title or "").strip()
    body_content = (body_content.get("text","") if isinstance(body_content,dict) else body_content or "").strip()

    chunk_inputs: list[dict[str, Any]] = []

    # body chunk
    if body_content.strip():
        chunk_inputs.append({
            "chunk_type": "body",
            "attachment_name": None,
            "text": body_content,
        })

    # attachment chunk
    for att in attachment_contents:
        text = (att.get("text") or "").strip()

        if not text:
            continue

        figure_match = re.search(r"\[(?:본문\s+)?그림\s+\d+\]", text)
        is_figure = att.get("type") in {
            "attachment_hwp_figure", "attachment_figure", "body_figure", "attachment_image",
        }
        chunk_inputs.append({
            "chunk_type": "body_figure" if att.get("type") == "body_figure" else "attachment",
            "attachment_name": att.get("name"),
            "text": text,
            "figure_marker": (
                figure_match.group(0)
                if is_figure and figure_match
                else None
            ),
            "independent_figure": is_figure,
        })

    results: list[tuple[int, str, str, str | None]] = []

    chunk_idx = 0

    for item in chunk_inputs:
        chunk_type = item["chunk_type"]
        attachment_name = item["attachment_name"]
        text = item["text"]
        figure_marker = item.get("figure_marker")

        # 꼬리표를 합치지 않은 순수한 본문 텍스트 기준 분할
        chunks = chunk_text(text, chunk_size=chunk_size, overlap=chunk_overlap)
        if item.get("independent_figure"):
            chunks = [text]
        if figure_marker:
            chunks = [
                chunk if figure_marker in chunk else f"{figure_marker}\n{chunk}"
                for chunk in chunks
            ]

        if not chunks:
            continue

        # 모든 쪼개진 개별 청크의 맨 앞에 공지 제목 꼬리표 부착
        if title:
            enriched_chunks = [f"[공지 제목: {title}]\n{c}" for c in chunks]
        else:
            enriched_chunks = chunks

        for chunk_text_value in enriched_chunks:
            results.append(
                (
                    chunk_idx,
                    chunk_text_value,
                    chunk_type,
                    attachment_name,
                )
            )

            chunk_idx += 1

    return results


def _prepare_source_chunks(title, body, attachments, size, overlap, paragraph_min_chars):
    from embedding.paragraphs import paragraph_ranges, slide_ranges
    from extractors.source_document import build_document, source_units, web_body_document
    if size < 1 or overlap < 0 or overlap >= size:
        raise ValueError("청크 크기는 양수이고 overlap은 청크 크기보다 작아야 합니다.")
    if paragraph_min_chars is not None and (overlap or not 0 <= paragraph_min_chars < size):
        raise ValueError("문단 청크는 중첩 없이 최대 길이보다 작은 병합 기준을 사용해야 합니다.")
    if isinstance(body, dict):
        body_document = body
    elif paragraph_min_chars is not None:
        body_document = web_body_document(body or "")
    else:
        body_document = build_document(body or "", format_name="html")
    body=body_document["text"]
    inputs = [("body", None, body_document)]
    for att in attachments:
        text = str(att.get("text") or "")
        # Inline figures already live in the ordered body. Do not duplicate
        # them as unrelated attachments after that body.
        if att.get("type") == "body_figure" and text and any(marker in (body or "") for marker in re.findall(r"\[(?:본문\s+)?그림\s+\d+(?:\s*·[^\]]+)?\]", text)):
            continue
        document = att.get("document") or build_document(text, filename=att.get("name") or "")
        if att.get("type") in {"attachment_figure", "attachment_hwp_figure", "body_figure", "attachment_image"}:
            document = {**document, "independent_figure": True}
        inputs.append(("body_figure" if att.get("type") == "body_figure" else "attachment", att.get("name"), document))
    result = []
    for kind, name, document in inputs:
        for text, source in source_units(document):
            if paragraph_min_chars and source.get('slide_number') is not None and not document.get('independent_figure'):
                ranges = slide_ranges(text, source['spans'], size)
            elif paragraph_min_chars is not None and not document.get("independent_figure"):
                ranges = paragraph_ranges(text, source['spans'], size, paragraph_min_chars, web_body=kind == 'body')
            else:
                protected = atomic_ranges(text, source["spans"], whole=document.get("independent_figure", False))
                ranges = ((start, end, None) for start, end in chunk_ranges(text, size, overlap, protected=protected))
            for start, end, search_unit in ranges:
                value = text[start:end]
                if value.strip():
                    spans = []
                    for span in source["spans"]:
                        a, b = max(start, span["start"]), min(end, span["end"])
                        if b > a:
                            spans.append({**{k:v for k,v in span.items() if k not in {"start", "end", "source_start"}},
                                          "start": a-start, "end": b-start,
                                          "source_start": span["source_start"]+a-span["start"],
                                          "source_end": span["source_start"]+b-span["start"]})
                    prefixes = _chart_context_prefix(spans, value)
                    if document.get("independent_figure"):
                        marker = next((s.get("figure_marker") for s in source["spans"] if s.get("figure_marker")), None)
                        if marker and marker not in value and marker not in prefixes:
                            prefixes += marker + "\n"
                    prefix = (f"[공지 제목: {title.strip()}]\n" if title and title.strip() else "") + prefixes
                    metadata = {**source, "spans": spans, "content_offset": len(prefix), "content_length": len(value)}
                    if search_unit is not None:
                        metadata['search_unit'] = search_unit
                    starts = [s["page_start"] for s in spans if s.get("page_start") is not None]
                    ends = [s.get("page_end") or s["page_start"] for s in spans if s.get("page_start") is not None]
                    if document.get("format") not in {"ppt", "pptx"}:
                        metadata.update(page_start=min(starts) if starts else None, page_end=max(ends) if ends else None)
                    result.append((len(result), prefix + value, kind, name, metadata))
    return result


def embed_document_chunks(
    title: str,
    body_content: str | dict,
    attachment_contents: list[dict] | None = None,
    *,
    paragraph_min_chars: int | None = None,
) -> list[tuple]:
    """원문 청크를 보존하고 런타임 모델로 검색용 입력을 임베딩한다."""
    settings = load_settings().get("embedding", {})
    from embedding.paragraphs import PARAGRAPH_SIZE
    prepared = prepare_document_chunks(
        title,
        body_content,
        attachment_contents,
        chunk_size=PARAGRAPH_SIZE if paragraph_min_chars is not None else int(settings.get("chunk_size", CHUNK_SIZE)),
        chunk_overlap=0 if paragraph_min_chars is not None else int(settings.get("chunk_overlap", CHUNK_OVERLAP)),
        include_provenance=True,
        paragraph_min_chars=paragraph_min_chars,
    )
    if not prepared:
        return []
    from embedding.search_inputs import embed_prepared
    embedder = get_embeddings(settings)
    with local_inference_slot(str(settings.get("provider") or "")):
        return embed_prepared(prepared, embedder, dimension=int(settings["dimension"]))



def embed_query(query: str, settings: dict | None = None) -> list[float]:
    """검색 쿼리 임베딩."""
    settings = settings if settings is not None else load_settings().get("embedding", {})
    with local_inference_slot(str(settings.get("provider") or "")):
        return get_embeddings(settings).embed_query(
            (query or "").strip()
        )
