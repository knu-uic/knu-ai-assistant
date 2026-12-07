"""Keep a MinerU list when the layout model supplies its container."""

from itertools import accumulate


_OBJECTS = {'table', 'image', 'chart', 'image_block', 'title', 'heading'}


def list_blocks(blocks):
    def contained(inner, outer):
        a, b, c, d = inner['bbox']
        x, y, right, bottom = outer['bbox']
        return x <= a < c <= right and y <= b < d <= bottom

    replaced = {}
    removed = set()
    for index, block in enumerate(blocks):
        if block['type'] != 'list' or (block.get('content') or '').strip():
            continue
        children = [idx for idx, child in enumerate(blocks) if idx != index and contained(child, block)
                    and (child.get('content') or '').strip()]
        if not children or any(idx in replaced or idx in removed or blocks[idx]['type'] in _OBJECTS for idx in children):
            continue
        present = [idx for idx in range(children[0], children[-1] + 1)
                   if (blocks[idx].get('content') or '').strip() or blocks[idx]['type'] in _OBJECTS]
        if present != children:
            continue
        items = [blocks[idx]['content'].strip() for idx in children]
        replaced[children[0]] = {**block, 'content': '\n'.join(items),
                                 'list_item_ends': [n - 1 for n in accumulate(len(item) + 1 for item in items)]}
        removed.update([index, *children[1:]])
    return [replaced.get(index, block) for index, block in enumerate(blocks) if index not in removed]


def text_structure(block):
    kind = block['type']
    if kind == 'list':
        return {'text_role': 'list', 'list_item_ends': block.get('list_item_ends', [])}
    return {'text_role': 'heading' if kind in {'title', 'heading'} else 'ocr'}
