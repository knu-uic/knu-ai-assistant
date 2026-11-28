"""Resolve chat title links against records retrieved during this turn."""

import re
from collections import Counter
from urllib.parse import urlsplit, urlunsplit

from config import HIDDEN_NOTICE_SOURCE_CODES


LMS_ORIGIN = "https://knulms.kongju.ac.kr"
ASSIGNMENT_FRAGMENT = "#knu-pick-assignment"
LECTURE_FRAGMENT = "#knu-pick-lecture"
NOTICE_FRAGMENT = "#knu-pick-notice-"
_APP_FRAGMENTS = re.compile(r"#knu-pick-(?:assignment|lecture|notice-[0-9]+)", re.IGNORECASE)
_NUMBER = re.compile(r"[1-9][0-9]{0,18}")
_ASSIGNMENT_PATH = re.compile(r"/courses/([1-9][0-9]{0,9})/assignments/([1-9][0-9]{0,18})/?")
_LECTURE_PATH = re.compile(r"/courses/([1-9][0-9]{0,9})/modules/items/([1-9][0-9]{0,18})/?")
_MARKDOWN_PUNCTUATION = re.compile(r"([\\`*_{}\[\]()<>#!|])")
_CODE_PATTERN = r"```[\s\S]*?(?:```|$)|~~~[\s\S]*?(?:~~~|$)|`[^`\r\n]*`"
_MARKDOWN_CODE = re.compile(_CODE_PATTERN)
_MARKDOWN_BRACKETS = re.compile(r"\\[^\r\n]|[\r\n]|\[|\](?:\(([^)\r\n]*)\))?")
_PROTECTED_TEXT = re.compile(rf"({_CODE_PATTERN}|https?://[^\s>]+)")
_REF_SCHEMES = ("knu-task:", "knu-lecture:", "knu-notice:")
_REF_SUFFIX = re.compile(r"\]\((knu-(?:task|lecture|notice):[^\s)]+)\)", re.IGNORECASE)


def _inline_links(text):
    """Find link labels with balanced brackets, including literal brackets in a title."""
    openings = []
    end = 0
    code_ranges = _MARKDOWN_CODE.finditer(text)
    code = next(code_ranges, None)
    for token in _MARKDOWN_BRACKETS.finditer(text):
        while code is not None and code.end() <= token.start():
            code = next(code_ranges, None)
        if code is not None and code.start() <= token.start():
            if token[0] in ("\r", "\n"):
                openings.clear()
            continue
        if token[0] in ("\r", "\n"):
            openings.clear()
        elif token[0] == "[":
            openings.append(token.start())
        elif token[0].startswith("]") and openings:
            start = openings.pop()
            if token[1] is not None and start >= end:
                end = token.end()
                yield start, end, text[start + 1:token.start()], token[1]


def _task_ids(task, kind):
    course_id = str(task.get("course_id") or "")
    url = task.get("url")
    parsed = _https_url(url)
    item_id = ""
    if url:
        if not parsed or parsed.netloc != "knulms.kongju.ac.kr":
            return None
        match = (_ASSIGNMENT_PATH if kind == "assignment" else _LECTURE_PATH).fullmatch(parsed.path)
        if match:
            if course_id and course_id != match[1]:
                return None
            course_id, item_id = match.groups()
        elif kind == "assignment" or parsed.path.rstrip("/") != f"/courses/{course_id}/modules":
            return None
    if not item_id:
        key = task.get("key") or task.get("external_id")
        prefix = "assignment:" if kind == "assignment" else f"lecture_item:{course_id}:"
        item_id = key.removeprefix(prefix) if isinstance(key, str) and key.startswith(prefix) else ""
    if not _NUMBER.fullmatch(course_id) or not _NUMBER.fullmatch(item_id):
        return None
    if int(course_id) > 2_147_483_647 or int(item_id) > 9_223_372_036_854_775_807:
        return None
    return course_id, item_id


def _https_url(url):
    if not isinstance(url, str) or any(c.isspace() or c in "\\<>" for c in url):
        return None
    try:
        parsed = urlsplit(url)
        if parsed.scheme == "https" and parsed.hostname and parsed.username is None and parsed.password is None:
            return parsed
    except ValueError:
        pass
    return None


def _task_references(value):
    if not isinstance(value, dict) or not isinstance(value.get("tasks"), list):
        return value, {}
    links, tasks = {}, []
    for task in value["tasks"]:
        kind = task.get("task_type") if isinstance(task, dict) else None
        ids = _task_ids(task, kind) if kind in ("assignment", "lecture") else None
        title = task.get("title") if ids else None
        if ids and isinstance(title, str) and title.strip():
            course_id, item_id = ids
            identity = f"{course_id}-{item_id}"
            if kind == "assignment":
                reference = f"knu-task:{identity}"
                url = f"{LMS_ORIGIN}/courses/{course_id}/assignments/{item_id}{ASSIGNMENT_FRAGMENT}"
                task = {**task, "task_ref": identity}
            else:
                reference = f"knu-lecture:{identity}"
                url = f"{LMS_ORIGIN}/courses/{course_id}/modules/items/{item_id}{LECTURE_FRAGMENT}"
                task = {**task, "lecture_ref": reference}
            links[reference] = {"title": " ".join(title.split()), "url": url}
        tasks.append(task)
    return {**value, "tasks": tasks}, links


def add_chat_references(tool, value):
    if tool == "knu_tasks_list":
        return _task_references(value)
    if tool not in ("knu_documents_lookup", "knu_documents_search") or not isinstance(value, dict):
        return value, {}

    links = {}

    def annotate_notice(row):
        if not isinstance(row, dict) or row.get("source_kind") != "notice" or row.get("source_code") in HIDDEN_NOTICE_SOURCE_CODES:
            return row
        identity = row.get("content_id", row.get("id"))
        title = row.get("title")
        origin = _https_url(row.get("url"))
        if type(identity) is not int or not 0 < identity <= 9_223_372_036_854_775_807 or not origin or not isinstance(title, str) or not title.strip():
            return row
        reference = f"knu-notice:{identity}"
        original = urlunsplit(origin._replace(fragment=""))
        links[reference] = {"title": " ".join(title.split()), "url": f"{original}{NOTICE_FRAGMENT}{identity}",
                            "source_url": row["url"]}
        return {**row, "notice_ref": reference}

    result = annotate_notice(value)
    for field in ("items", "candidates"):
        rows = value.get(field)
        if isinstance(rows, list):
            result = {**result, field: [annotate_notice(row) for row in rows]}
    return result, links


def render_chat_links(text, links):
    def markdown_link(link):
        title = _MARKDOWN_PUNCTUATION.sub(r"\\\1", link["title"])
        return f"[{title}]({link['url'].replace('(', '%28').replace(')', '%29')})"

    # App targets come from retrieved records. A model may still cite their titles as plain text.
    text = _APP_FRAGMENTS.sub("", text)
    aliases = [(link["title"], link) for link in links.values()]
    aliases.extend((link["title"].split(" · ", 1)[1], link) for ref, link in links.items()
                   if ref.startswith("knu-lecture:") and " · " in link["title"])
    title_counts = Counter(title for title, _ in aliases)
    by_title = {title: link for title, link in aliases if title_counts[title] == 1}
    by_source = {link["source_url"]: link for link in links.values() if link.get("source_url")}
    by_source.update({link["url"].removesuffix(LECTURE_FRAGMENT): link for ref, link in links.items()
                      if ref.startswith("knu-lecture:")})
    titles = "|".join(re.escape(title) for title in sorted(by_title, key=len, reverse=True))
    title_pattern = re.compile(rf"(?<!\w)(?:{titles})(?!\w)") if titles else None

    def infer_titles(plain):
        return title_pattern.sub(lambda match: markdown_link(by_title[match[0]]), plain) if title_pattern else plain

    def render_unlinked(plain):
        parts = []
        offset = 0
        for match in _REF_SUFFIX.finditer(plain):
            prefix = plain[offset:match.start()]
            link = links.get(match[1].lower())
            # Some model labels omit the opening bracket. Anchor the repair to the retrieved title.
            title = None if link is None else next((candidate for candidate in (
                _MARKDOWN_PUNCTUATION.sub(r"\\\1", link["title"]), link["title"],
            ) if prefix.endswith(candidate)), None)
            if title is None:
                parts.append(infer_titles(prefix))
            else:
                parts.extend((infer_titles(prefix[:-len(title)]), markdown_link(link)))
            offset = match.end()
        parts.append(infer_titles(plain[offset:]))
        return "".join(parts)

    def render_titles(plain):
        parts = _PROTECTED_TEXT.split(plain)
        for index in range(0, len(parts), 2):
            parts[index] = render_unlinked(parts[index])
        return "".join(parts)

    def render_prose(prose):
        parts = []
        offset = 0
        for start, end, label, destination in _inline_links(prose):
            parts.append(render_titles(prose[offset:start]))
            if destination.lower().startswith(_REF_SCHEMES) and prose[start - 1:start] != "!":
                link = links.get(destination.lower())
                parts.append(markdown_link(link) if link else render_titles(label))
            elif destination in by_source and prose[start - 1:start] != "!":
                # Keep source links with labels such as '원문 보기' as the model wrote them.
                link = by_source[destination]
                visible_title = re.sub(r"\\([\\`*_{}\[\]()<>#!|])", r"\1", label)
                parts.append(markdown_link(link) if by_title.get(visible_title) == link else prose[start:end])
            else:
                parts.append(prose[start:end])
            offset = end
        parts.append(render_titles(prose[offset:]))
        return "".join(parts)

    return render_prose(text)
