"""Coalesce ranked slices of the same source paragraph for display."""

from dataclasses import dataclass, replace


@dataclass(frozen=True)
class _Passage:
    rank: int
    row: dict
    prefix: str
    text: str
    span: dict
    parent_ids: frozenset[int]

    @property
    def start(self):
        return self.span['source_start']

    @property
    def end(self):
        return self.span['source_end']

    def display_row(self):
        source = {
            **self.row['source'], 'spans': [self.span],
            'content_length': len(self.text),
        }
        if len(self.parent_ids) > 1:
            source.pop('parent_chunk_id', None)
            source['parent_chunk_ids'] = sorted(self.parent_ids)
        return {**self.row, 'content': self.prefix + self.text, 'source': source}


def _passage(row, rank):
    source = row['source']
    block = source.get('block_id')
    parent_id = source.get('parent_chunk_id')
    offset = source.get('content_offset')
    content = row['content']
    if (source.get('kind') != 'document_blocks' or not isinstance(block, str) or not block
            or type(parent_id) is not int or type(offset) is not int or not 0 <= offset < len(content)):
        return None
    asset_id = row['attachment_id']
    if type(asset_id) is not int and (row['chunk_type'] != 'body' or row['attachment_name']):
        return None
    spans = [span for span in (source.get('spans') or ())
             if span.get('block_id') == block and span.get('kind') == 'text'
             and span.get('origin') == 'extracted']
    if len(spans) != 1:
        return None
    span, = spans
    start, end = span.get('source_start'), span.get('source_end')
    if type(start) is not int or type(end) is not int or start < 0 or end - start != len(content) - offset:
        return None
    location = tuple(span.get(field) for field in ('page_start', 'page_end', 'slide_number', 'sheet_name'))
    key = row['content_id'], asset_id, block, location
    return key, _Passage(rank, row, content[:offset], content[offset:], span, frozenset({parent_id}))


def _combine(left, right, max_chars):
    start, end = max(left.start, right.start), min(left.end, right.end)
    if end <= start:
        return None
    overlap = left.text[start - left.start:end - left.start]
    if overlap != right.text[start - right.start:end - right.start]:
        return None
    leading, trailing = (left, right) if left.start <= right.start else (right, left)
    top = left if left.rank < right.rank else right
    text = leading.text + trailing.text[leading.end - trailing.start:]
    if len(top.prefix) + len(text) > max_chars:
        return None
    span = {**top.span, 'start': 0, 'end': len(text),
            'source_start': leading.start, 'source_end': max(left.end, right.end)}
    return replace(top, span=span, text=text, parent_ids=left.parent_ids | right.parent_ids)


def merge_overlapping_evidence(ranked, max_chars):
    """Keep the best rank, preserve source order, and refill from later candidates."""
    groups = {}
    slots = list(ranked)
    for rank, row in enumerate(ranked):
        found = _passage(row, rank)
        if found is None:
            continue
        key, passage = found
        others = []
        for candidate in groups.get(key, ()):
            merged = _combine(candidate, passage, max_chars)
            if merged is None:
                others.append(candidate)
                continue
            slots[passage.rank] = slots[candidate.rank] = None
            passage = merged
        if passage.rank != rank:
            slots[passage.rank] = passage.display_row()
        groups[key] = [*others, passage]
    return [row for row in slots if row is not None]
