"""Character ranges that retrieval must keep intact, independent of file format."""
from __future__ import annotations

import re
from html.parser import HTMLParser


class _HTMLRanges(HTMLParser):
    def __init__(self, text):
        super().__init__(convert_charrefs=False)
        self.text = text
        self.lines = [0] + [m.end() for m in re.finditer("\n", text)]
        self.opened = {"table": []}
        self.ranges = []

    def _position(self):
        line, column = self.getpos()
        return self.lines[line - 1] + column

    def handle_starttag(self, tag, attrs):
        start = self._position()
        if tag in self.opened:
            self.opened[tag].append(start)
        elif tag == "img":
            self.ranges.append((start, start + len(self.get_starttag_text())))

    def handle_startendtag(self, tag, attrs):
        if tag in {"table", "img"}:
            start = self._position()
            self.ranges.append((start, start + len(self.get_starttag_text())))

    def handle_endtag(self, tag):
        if tag in self.opened and self.opened[tag]:
            start = self.opened[tag].pop()
            if not self.opened[tag]:
                end = self.text.find(">", self._position()) + 1
                self.ranges.append((start, end))


def _merge(ranges):
    result = []
    for start, end in sorted(ranges):
        if end <= start:
            continue
        if result and start < result[-1][1]:
            result[-1] = (result[-1][0], max(result[-1][1], end))
        else:
            result.append((start, end))
    return result


def atomic_ranges(text, spans=(), *, whole=False):
    """Keep nested tables, figure parts and charts intact; never invent content.

    Structured spans supplement the text notation. Independent image assets
    protect their entire OCR/description even when it contains paragraphs.
    """
    if whole:
        return [(0, len(text))] if text else []
    structured = [
        (int(span["start"]), int(span["end"]))
        for span in spans
        if span.get("kind") in {"table", "chart", "figure", "embedded_object"}
    ]
    parser = _HTMLRanges(text)
    parser.feed(text)
    parser.close()
    ranges = [*structured, *parser.ranges]
    sheets = list(re.finditer(r"^\[Sheet:[^\n]+\]", text, re.MULTILINE))
    for index, sheet in enumerate(sheets):
        start = sheet.start()
        boundary = sheets[index + 1].start() if index + 1 < len(sheets) else len(text)
        section = text[start:boundary]
        end = re.search(r"^\[End Sheet:[^\n]+\]", section, re.MULTILINE)
        ranges.append((start, start + (end.end() if end else len(section.rstrip()))))

    for pattern in (
        r"^(?:\[표 행 \d+\][^\n]*(?:\n|$))+",
        r"^(?:\[PDF \d+페이지 표 \d+\]\n)?\[표 헤더\][^\n]*(?:\n\[행\][^\n]*)+",
        r"^\[(?P<label>(?:본문 )?그림 \d+)\][\s\S]*?^\[(?P=label) 끝\]",
        r"\[(?:본문 )?그림 \d+\]\n(?:[^\n]+\n)*?\[그림 설명\][^\n]*",
    ):
        ranges.extend((match.start(), match.end()) for match in re.finditer(pattern, text, re.MULTILINE))
    # An unfinished source table is kept intact to EOF, not split into rows.
    for stack in parser.opened.values():
        if stack:
            ranges.append((stack[0], len(text)))

    ranges.extend((m.start(), m.end()) for m in re.finditer(r"!\[[^\]]*\]\([^\n]*?\)", text))
    lines = list(re.finditer(r"[^\n]*(?:\n|$)", text))
    pipe_start, divider = None, False
    for line in lines:
        value = line.group().strip()
        if "|" in value:
            pipe_start = line.start() if pipe_start is None else pipe_start
            divider = divider or bool(re.fullmatch(r":?-+:?\s*(?:\|\s*:?-+:?\s*)+", value.strip("| \t")))
        else:
            if pipe_start is not None and divider:
                ranges.append((pipe_start, line.start()))
            pipe_start, divider = None, False
    if pipe_start is not None and divider:
        ranges.append((pipe_start, len(text)))

    return _merge(ranges)


def chunk_ranges(text, size, overlap, *, protected=()):
    """Split prose with overlap, allowing complete objects to exceed size.

    Overlap never contains an object's tail. After an oversized object, the
    next chunk advances beyond it rather than repeating it indefinitely.
    """
    if size < 1 or overlap < 0 or overlap >= size:
        raise ValueError("청크 크기는 양수이고 overlap은 청크 크기보다 작아야 합니다.")
    start, n, previous_end = 0, len(text), -1
    while start < n:
        end = min(start + size, n)
        if end < n:
            newline = text.rfind("\n", start + 1, end)
            if newline >= start + int(size * 0.6):
                end = newline + 1
        for a, b in protected:
            if a < end < b:
                end = a if a > start and text[start:a].strip() else b
                break
        if end <= previous_end:
            start = previous_end
            continue
        yield start, end
        previous_end = end
        if end >= n:
            break
        proposed = max(start + 1, end - overlap)
        if proposed > 0 and text[proposed - 1] != "\n":
            newline = text.find("\n", proposed, min(n, proposed + overlap + 1))
            if newline != -1:
                proposed = newline + 1
        # This also discards overlap consisting only of a complete object.
        for a, b in protected:
            if a <= proposed < b:
                proposed = b if b <= end else a
                break
        # Overlap may begin in whitespace/prose before a whole short object.
        # Advance past every consumed object in that overlap, not only one
        # containing the proposed start, so nested empty sheets aren't copied.
        proposed = max([proposed] + [b for a, b in protected if proposed < b <= end])
        start = max(start + 1, min(proposed, end))
