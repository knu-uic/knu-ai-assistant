"""Search ranges based on the document's own paragraph and list boundaries."""
from __future__ import annotations

import re
from itertools import chain


PARAGRAPH_SIZE = 420
SHORT_PARAGRAPH_SIZE = 100
_BLANK_LINE = re.compile(r"\r?\n[ \t]*\r?\n(?:[ \t]*\r?\n)*")
_SENTENCE_END = re.compile(r"(?:[.!?…。！？]+[\"'”’»）)\]」』】]*)(?=\s|$)")


def paragraph_ranges(text, spans, size, merge_below, *, web_body=False):
    """Yield nonoverlapping ranges and the search unit of each joined range."""
    pending = None
    for span, start, end in _paragraph_units(text, spans, web_body):
        role = span.get('text_role')
        paragraph = span['kind'] == 'text' and not span.get('figure_marker') and role in (None, 'plain', 'paragraph')
        section = span.get('section_id')
        scope = (section,) if paragraph and (section is not None or web_body) else None
        order = span['order']
        if pending is not None:
            first, previous_end, previous_scope, previous_order, joined = pending
            if (scope is not None and scope == previous_scope and previous_order <= order <= previous_order + 1
                    and previous_end - first < merge_below and end - first <= size):
                pending = first, end, scope, order, True
                continue
            yield first, previous_end, 'merged_paragraphs' if joined else None
            pending = None
        if span['kind'] != 'text' or role == 'heading' or span.get('figure_marker'):
            yield start, end, None
        elif scope is not None and end - start < merge_below:
            pending = start, end, scope, order, False
        elif role == 'list':
            ends = (start + offset for offset in span.get('list_item_ends', ()))
            for begin, finish in _split_at_boundaries(text, start, end, size, ends):
                yield begin, finish, None
        else:
            for begin, finish in _sentence_ranges(text, start, end, size):
                yield begin, finish, None
    if pending is not None:
        first, end, _, _, joined = pending
        yield first, end, 'merged_paragraphs' if joined else None


def _paragraph_units(text, spans, web_body):
    for span in spans:
        start, end = span['start'], span['end']
        # Older web bodies can contain many paragraphs in a single source block.
        if web_body and span['kind'] == 'text' and span.get('text_role') is None and not span.get('figure_marker'):
            for separator in _BLANK_LINE.finditer(text, start, end):
                if text[start:separator.start()].strip():
                    yield span, start, separator.start()
                start = separator.end()
        if text[start:end].strip():
            yield span, start, end


def slide_ranges(text, spans, size):
    """Pack a single slide's text at paragraph boundaries and keep tables separate."""
    pending = None
    for span in spans:
        start, end = span['start'], span['end']
        if not text[start:end].strip():
            continue
        mergeable = span['kind'] == 'text' and not span.get('figure_marker')
        if pending is not None and (not mergeable or end - pending[0] > size):
            yield *pending, 'slide_text'
            pending = None
        if not mergeable:
            yield start, end, None
        elif end - start > size:
            for begin, finish in _sentence_ranges(text, start, end, size):
                yield begin, finish, 'slide_text'
        else:
            pending = (pending[0] if pending is not None else start), end
    if pending is not None:
        yield *pending, 'slide_text'


def _sentence_ranges(text, start, end, size):
    ends = (match.end() for match in _SENTENCE_END.finditer(text, start, end))
    yield from _split_at_boundaries(text, start, end, size, ends)


def _split_at_boundaries(text, start, end, size, boundaries):
    piece_start = unit_start = start
    for unit_end in chain(boundaries, (end,)):
        if not unit_start < unit_end <= end:
            continue
        if unit_start > piece_start and unit_end - piece_start > size:
            yield piece_start, unit_start
            piece_start = unit_start
            while piece_start < unit_end and text[piece_start].isspace():
                piece_start += 1
        unit_start = unit_end
    if piece_start < end:
        yield piece_start, end
