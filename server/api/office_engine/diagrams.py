"""Derive searchable connections from native endpoints, containment and line paths.

No diagram vocabulary or LLM inference is used. Ambiguous junctions/labels are
left unresolved; a line without an arrowhead remains an undirected connection.
Coordinates use the native 1/100 mm slide coordinate system.
"""
from __future__ import annotations
import math


def _rect(shape):
    b = shape['bbox']
    return b['x'], b['y'], b['x'] + b['width'], b['y'] + b['height']


def _contains(outer, inner):
    a, b = _rect(outer), _rect(inner)
    return a[0] - 2 <= b[0] and a[1] - 2 <= b[1] and a[2] + 2 >= b[2] and a[3] + 2 >= b[3]


def _area(shape):
    b = shape['bbox']
    return max(0, b['width']) * max(0, b['height'])


def _endpoint(shape, shapes, targets):
    if shape is None:
        return None
    text = shape.get('text', '').strip()
    members = [shape] if text else [s for s in shapes if s.get('text', '').strip() and not s.get('connection')
        and _contains(shape, s) and not any(t is not shape and _area(t) < _area(shape) and _contains(t, s) for t in targets)]
    if not members:
        return None
    # A group's text objects are flattened by UNO; paths retain membership.
    descendants = [s for s in members if s['path'].startswith(shape['path'] + '.')]
    if descendants:
        members = descendants
    members.sort(key=lambda s: (s['bbox']['y'], s['bbox']['x']))
    first = members[0]
    top = [s for s in members if abs(s['bbox']['y'] - first['bbox']['y']) <= max(2, first['bbox']['height'] / 4)]
    if len(top) != 1:
        return None
    return {'shape_path': shape['path'], 'label': first['text'].strip().splitlines()[0],
            'label_path': first['path'], 'member_paths': [s['path'] for s in members],
            'match_method': 'native_text' if text else 'group_header' if descendants else 'contained_header'}


def _boundary_endpoint(point, shapes, endpoints):
    candidates = []
    x, y = point
    for shape in shapes:
        if shape['path'] not in endpoints:
            continue
        a, b, c, d = _rect(shape)
        if a - 2 <= x <= c + 2 and b - 2 <= y <= d + 2 and min(abs(x-a), abs(x-c), abs(y-b), abs(y-d)) <= 2:
            candidates.append(shape)
    if not candidates or len({endpoints[s['path']]['label'] for s in candidates}) != 1:
        return None
    shape = max(candidates, key=_area)
    return {**endpoints[shape['path']], 'attachment_method': 'endpoint_on_boundary'}


def _distance(point, start, end):
    dx, dy = end[0] - start[0], end[1] - start[1]
    t = max(0, min(1, ((point[0]-start[0])*dx + (point[1]-start[1])*dy) / (dx*dx+dy*dy))) if dx or dy else 0
    return math.hypot(point[0]-start[0]-t*dx, point[1]-start[1]-t*dy)


def _box_distance(box, start, end):
    a, b, c, d = box
    low, high = 0, 1
    # Slab clipping also detects segments passing through a label rectangle.
    for p, delta, lo, hi in [(start[0], end[0]-start[0], a, c), (start[1], end[1]-start[1], b, d)]:
        if delta:
            t, u = sorted(((lo-p)/delta, (hi-p)/delta))
            low, high = max(low, t), min(high, u)
        elif not lo <= p <= hi:
            low, high = 1, 0
            break
    if low <= high:
        return 0
    corners = [(a,b), (a,d), (c,b), (c,d)]
    return min([_distance(p, start, end) for p in corners] +
               [math.hypot(max(a-p[0], 0, p[0]-c), max(b-p[1], 0, p[1]-d)) for p in [start,end]])


def _arrow(marker):
    # Diamonds/circles and unrecognized/localized markers do not imply arrows.
    value = str(marker or '').lower()
    return value.startswith(('arrow', 'stealth', 'triangle')) or '화살표' in value


def slide_connections(page):
    shapes = page['shapes']
    by_id = {s['unoId']: s for s in shapes if s.get('unoId')}
    connectors = [s for s in shapes if s.get('connection')]
    targets = [by_id[ident] for s in connectors for ident in [s['connection'].get('start'), s['connection'].get('end')] if ident in by_id]
    candidates = [s for s in shapes if not s.get('connection') and not s.get('image') and not s.get('table')
                  and not s.get('chart') and _area(s) > 0]
    endpoints = {s['path']: endpoint for s in candidates if (endpoint := _endpoint(s, shapes, targets))}
    nodes, edges, warnings, relations = [], [], [], []

    def node(point, endpoint):
        index = next((i for i, n in enumerate(nodes) if math.dist(n['point'], point) <= 2), None)
        if index is None:
            index = len(nodes)
            nodes.append({'point': point, 'edges': [], 'endpoints': []})
        if endpoint:
            nodes[index]['endpoints'].append(endpoint)
        return index

    for shape in connectors:
        connection = shape['connection']
        ends = []
        for side in ['start', 'end']:
            target = by_id.get(connection.get(side))
            endpoint = endpoints.get(target['path']) if target else None
            p = connection.get(side+'Position')
            point = (p['x'], p['y']) if p else None
            if target and endpoint:
                endpoint = {**endpoint, 'attachment_method': 'native_shape_id'}
            elif target is None and point:
                endpoint = _boundary_endpoint(point, candidates, endpoints)
            ends.append((point, endpoint))
        if all(p for p, _ in ends):
            ends = [node(p, endpoint) for p, endpoint in ends]
            edge = len(edges)
            edges.append({'shape': shape, 'nodes': ends})
            for end in ends:
                nodes[end]['edges'].append(edge)
        elif all(endpoint for _, endpoint in ends):
            relations.append({'start': ends[0][1], 'end': ends[1][1], 'parts': [(shape, False)]})
        else:
            warnings.append(f"Slide {page['slide']} connector {shape['path']}: endpoints unresolved.")

    def named(index):
        values = nodes[index]['endpoints']
        return values[0] if values and len({e['shape_path'] for e in values}) == 1 else None

    seen = set()
    for first, edge in enumerate(edges):
        if first in seen:
            continue
        anchor = next((i for i in edge['nodes'] if named(i)), None)
        if anchor is None:
            continue
        current, index, parts, walked = anchor, first, [], set()
        while index not in walked and index not in seen:
            walked.add(index)
            edge = edges[index]
            reverse = edge['nodes'][0] != current
            parts.append((edge['shape'], reverse))
            current = edge['nodes'][0 if reverse else 1]
            if named(current):
                relations.append({'start': named(anchor), 'end': named(current), 'parts': parts})
                break
            # Branches, conflicting endpoints and cycles are never guessed.
            if nodes[current]['endpoints'] or len(nodes[current]['edges']) != 2:
                break
            index = next(e for e in nodes[current]['edges'] if e != index)
        else:
            current = None
        seen.update(walked)
        if current is None or not named(current):
            warnings.append(f"Slide {page['slide']} connector chain {parts[0][0]['path']}: junction or endpoint unresolved.")
    for i, edge in enumerate(edges):
        if i not in seen:
            warnings.append(f"Slide {page['slide']} connector {edge['shape']['path']}: no resolved endpoint.")

    endpoint_paths = {r[side]['shape_path'] for r in relations for side in ['start', 'end']}
    owned = {p for path in endpoint_paths for p in endpoints[path]['member_paths']} | endpoint_paths
    # Use actual line segments, not the bounding box of an elbow connector.
    for relation in relations:
        relation['labels'] = [s for s, _ in relation['parts'] if s.get('text', '').strip()]
        relation['segments'] = []
        for shape, _ in relation['parts']:
            connection = shape['connection']
            if connection.get('curved'):
                continue
            for path in connection.get('paths', []):
                relation['segments'].extend(((a['x'], a['y']), (b['x'], b['y'])) for a, b in zip(path, path[1:]))
    for shape in shapes:
        text = shape.get('text', '').strip()
        if not text or shape['path'] in owned or shape.get('connection') or '\n' in text or len(text) > 120:
            continue
        if (page.get('width') and shape['bbox']['width'] > page['width'] * .4) or (page.get('height') and shape['bbox']['height'] > page['height'] * .08):
            continue
        ranked = sorted((min(_box_distance(_rect(shape), a, b) for a, b in r['segments']), i)
                        for i, r in enumerate(relations) if r['segments'])
        height = shape['bbox']['height']
        if ranked and ranked[0][0] <= height * 2:
            if len(ranked) > 1 and ranked[1][0] - ranked[0][0] <= height / 4:
                warnings.append(f"Slide {page['slide']} label {shape['path']}: multiple nearby connectors; left unassigned.")
            else:
                relations[ranked[0][1]]['labels'].append(shape)

    output = []
    for relation in relations:
        first, reverse_first = relation['parts'][0]
        last, reverse_last = relation['parts'][-1]
        start_marker = first['connection'].get('endMarker' if reverse_first else 'startMarker')
        end_marker = last['connection'].get('startMarker' if reverse_last else 'endMarker')
        arrow = '↔' if _arrow(start_marker) and _arrow(end_marker) else '←' if _arrow(start_marker) else '→' if _arrow(end_marker) else '—'
        labels = sorted(relation['labels'], key=lambda s: (s['bbox']['y'], s['bbox']['x']))
        text = relation['start']['label'] + ' ' + arrow + ' ' + relation['end']['label']
        if labels:
            text += ' (관계 표기: ' + '; '.join(s['text'].strip() for s in labels) + ')'
        paths = [s['path'] for s, _ in relation['parts']]
        metadata = {key: relation[key] for key in ['start', 'end']}
        metadata.update(connector_paths=paths, label_paths=[s['path'] for s in labels],
                        start_marker=start_marker or '', end_marker=end_marker or '', symbol=arrow)
        output.append({'text': text, 'metadata': metadata, 'shape_path': paths[0], 'bbox': first['bbox']})
    return output, warnings
