"""Preserve the explicit paragraph, heading, list and table structure of a web body."""
from __future__ import annotations

import re
from itertools import accumulate

from bs4 import Tag

from office_engine.blocks import table_from_html


_HEADINGS = {'h1', 'h2', 'h3', 'h4', 'h5', 'h6'}
_SECTIONS = {'article', 'section', 'aside', 'header', 'footer', 'nav'}
_WRAPPERS = {'address', 'blockquote', 'div', 'fieldset', 'figure', 'figcaption', 'form', 'main'}
_FIGURE_MARKER = re.compile(r'(\[본문 그림 \d+\])')


def clean_body_text(value):
    value = re.sub(r'[ \t]+\n', '\n', value.replace('\r', ''))
    value = re.sub(r'\n[ \t]+', '\n', value)
    return re.sub(r'\n{3,}', '\n\n', value).strip()


def html_body_blocks(root, render, inline_blocks):
    blocks = []
    section = 0

    def add_text(value, role, **details):
        if not value:
            return
        if not any(marker in inline_blocks for marker in _FIGURE_MARKER.findall(value)):
            blocks.append({'kind': 'text', 'text': value, 'text_role': role, **details})
            return
        for part in _FIGURE_MARKER.split(value):
            if part in inline_blocks:
                blocks.extend(inline_blocks[part])
            elif part.strip():
                # A figure interrupts the text. Original list offsets no longer apply.
                blocks.append({'kind': 'text', 'text': part.strip(), 'text_role': 'plain'})

    def visit(parent):
        nonlocal section
        inline = []

        def flush():
            value = clean_body_text(''.join(inline))
            inline.clear()
            for part in value.split('\n\n'):
                add_text(part, 'plain')

        for node in parent.children:
            name = node.name if isinstance(node, Tag) else None
            if name in _HEADINGS:
                flush()
                section += 1
                add_text(clean_body_text(render(node)), 'heading')
            elif name in _SECTIONS or name == 'hr':
                flush()
                section += 1
                visit(node)
                section += 1
            elif name in _WRAPPERS or (name == 'p' and node.find(['table', 'ol', 'ul'])):
                flush()
                visit(node)
            elif name in {'ol', 'ul'}:
                flush()
                items = [clean_body_text(render(item)) for item in node.find_all('li', recursive=False)]
                items = [item for item in items if item]
                if items:
                    ends = [total - 1 for total in accumulate(len(item) + 1 for item in items)]
                    add_text('\n'.join(items), 'list', list_item_ends=ends)
                else:
                    visit(node)
            elif name == 'table':
                flush()
                markup = render(node)
                blocks.append({'kind': 'table', 'table': table_from_html(markup)})
                for marker in _FIGURE_MARKER.findall(markup):
                    blocks.extend(inline_blocks.get(marker, ()))
            elif name == 'p':
                flush()
                add_text(clean_body_text(render(node)), 'paragraph', section_id=section)
            elif name == 'pre':
                flush()
                add_text(clean_body_text(render(node)), 'plain')
            else:
                inline.append(render(node))
        flush()

    if root is not None:
        visit(root)
    return blocks
