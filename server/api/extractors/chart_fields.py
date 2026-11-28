"""Read embedded chart data without executing objects or estimating values."""
from decimal import Decimal, InvalidOperation
from xml.etree import ElementTree as ET

NS = {"c": "http://schemas.openxmlformats.org/drawingml/2006/chart",
      "a": "http://schemas.openxmlformats.org/drawingml/2006/main"}


def _chart_text(element):
    if element is None:
        return ""
    paragraphs = element.findall(".//c:rich/a:p", NS)
    if paragraphs:
        return "\n".join("".join(node.text or "" for node in p.findall(".//a:t", NS)) for p in paragraphs)
    return element.findtext(".//c:strRef/c:strCache/c:pt/c:v", default="", namespaces=NS)


def _attribute(element, path, attribute="val"):
    node = element.find(path, NS) if element is not None else None
    return node.get(attribute) if node is not None else None


def _text_status(element, value):
    if value.strip():
        return "parsed"
    # A title element can contain only formatting. An unresolved formula or
    # other text payload is different from an empty/absent title.
    text = element.find("c:tx", NS) if element is not None else None
    return "unavailable" if text is not None and any((node.text or "").strip() for node in text.iter()) else "not_present"


def _xml_property(node):
    """Preserve declared names/attributes, including unfamiliar chart options."""
    namespace, _, name = node.tag[1:].partition("}") if node.tag.startswith("{") else ("", "", node.tag)
    value = {"name": name, "namespace": namespace, "attributes": dict(node.attrib)}
    if node.text is not None:
        value["text"] = node.text
    if len(node):
        value["children"] = [_xml_property(child) for child in node]
    return value


def _number(value):
    try:
        return value if Decimal(value).is_finite() else None
    except (InvalidOperation, TypeError, ValueError):
        return None


def _xml_metadata(root):
    """Read declared metadata. Keep axis IDs; don't guess X/Y from XML order."""
    title_node = root.find(".//c:chart/c:title", NS)
    title = _chart_text(title_node)
    if not title.strip():
        title = ""
    title_status = _text_status(title_node, title)
    axes, unresolved = [], title_status == "unavailable"
    plot = root.find(".//c:plotArea", NS)
    if plot is not None:
        for node in plot:
            kind = node.tag.rsplit("}", 1)[-1]
            if kind not in {"catAx", "valAx", "dateAx", "serAx"}:
                continue
            axis_title = node.find("c:title", NS)
            label = _chart_text(axis_title)
            if not label.strip():
                label = ""
            label_status = _text_status(axis_title, label)
            unit = node.find("c:dispUnits", NS)
            axes.append({"id": _attribute(node, "c:axId"), "type": kind,
                         "position": _attribute(node, "c:axPos"), "label": label,
                         "labelStatus": label_status,
                         "numberFormat": _attribute(node, "c:numFmt", "formatCode"),
                         "displayUnits": {"builtIn": _attribute(unit, "c:builtInUnit"),
                                          "custom": _attribute(unit, "c:custUnit"),
                                          "label": _chart_text(unit.find("c:dispUnitsLbl", NS)) if unit is not None else ""}
                                         if unit is not None else None})
            unresolved |= label_status == "unavailable"
    legend_node = root.find(".//c:chart/c:legend", NS)
    legend = {"present": legend_node is not None, "position": _attribute(legend_node, "c:legendPos"),
              "hiddenIndices": [_attribute(entry, "c:idx") for entry in legend_node.findall("c:legendEntry", NS)
                                if _attribute(entry, "c:delete") in {"1", "true"}]} if legend_node is not None else {"present": False}
    return {"title": title, "axes": axes, "legend": legend,
            "metadataStatus": "partial" if unresolved else "parsed",
            "metadataFields": {"title": title_status,
                               "axes": "parsed" if axes else "not_present",
                               "units": "parsed" if any(a.get("numberFormat") or a.get("displayUnits") for a in axes) else "not_present",
                               "legend": "parsed" if legend_node is not None else "not_present"}}


_DATA_SOURCES = {"numRef", "numLit", "strRef", "strLit", "multiLvlStrRef"}
_PLOT_FIELDS = {"cat", "val", "xVal", "yVal", "bubbleSize"}
_SERIES_METADATA = {"idx", "order", "tx", "spPr", "marker", "dPt", "dLbls",
                    "trendline", "errBars", "invertIfNegative", "pictureOptions",
                    "explosion", "smooth", "shape"}


def _local(node):
    return node.tag.rsplit("}", 1)[-1]


def _data_fields(element, *, skip=(), preserve_unknown=False):
    """Discover data containers rather than dispatching on chart kinds.

    Keep paths, formulas, original strings and sparse levels. Unknown payloads
    remain inspectable and cannot count as successfully extracted data.
    """
    fields = []

    def visit(node, path):
        sources = [child for child in node if child.tag in
                   {f"{{{NS['c']}}}{name}" for name in _DATA_SOURCES}]
        if sources or (len(path) == 1 and _local(node) in _PLOT_FIELDS):
            field = {"name": _local(node), "path": "/".join(path),
                     "source": _xml_property(node), "points": [], "status": "unavailable"}
            if len(sources) != 1:
                fields.append(field)
                return
            source = sources[0]
            kind = _local(source)
            field.update(sourceType=kind, formula=source.findtext("c:f", namespaces=NS),
                         numberFormat=source.findtext(".//c:formatCode", namespaces=NS))
            cache = (source.find("c:multiLvlStrCache", NS) if kind == "multiLvlStrRef" else
                     source.find("c:numCache", NS) if kind == "numRef" else
                     source.find("c:strCache", NS) if kind == "strRef" else source)
            if cache is None:
                fields.append(field)
                return
            field["declaredCount"] = _attribute(cache, "c:ptCount")
            numeric = kind in {"numRef", "numLit"}

            def read_points(container):
                result = [{"index": p.get("idx"), "value": p.findtext("c:v", namespaces=NS)}
                          for p in container.findall("c:pt", NS)]
                for point in result:
                    point["status"] = ("parsed" if point["value"] is not None and
                                       (not numeric or _number(point["value"]) is not None) else "unavailable")
                return result

            if kind == "multiLvlStrRef":
                field["levels"] = [{"index": i, "points": read_points(level)}
                                   for i, level in enumerate(cache.findall("c:lvl", NS))]
                point_sets = [level["points"] for level in field["levels"]]
            else:
                field["points"] = read_points(cache)
                point_sets = [field["points"]]
            indices = {p["index"] for points in point_sets for p in points}
            valid = bool(indices) and all(
                len({p["index"] for p in points}) == len(points) and
                all(str(p["index"]).isdigit() and p["status"] == "parsed" for p in points)
                for points in point_sets)
            count = field["declaredCount"]
            if count is not None and count != str(len(indices)):
                valid = False
            if any(child.tag not in {f"{{{NS['c']}}}{name}" for name in
                                     {"formatCode", "ptCount", "pt", "lvl"}} for child in cache) or any(
                    child.tag != f"{{{NS['c']}}}pt" for level in cache.findall("c:lvl", NS) for child in level):
                valid = False
            field["status"] = "parsed" if valid else "partial" if indices else "unavailable"
            fields.append(field)
            return
        # A future/extension payload must not disappear as a successful parse.
        if (_local(node) == "extLst" and len(node)) or any(_local(child) in {"pt", "f"} for child in node):
            fields.append({"name": _local(node), "path": "/".join(path),
                           "source": _xml_property(node), "points": [], "status": "unavailable"})
            return
        counts = {}
        for child in node:
            name = _local(child)
            counts[name] = counts.get(name, 0) + 1
            part = name if sum(_local(c) == name for c in node) == 1 else f"{name}[{counts[name]-1}]"
            visit(child, path + [part])

    counts = {}
    for node in element:
        name = _local(node)
        if name == "tx" or name in skip:
            continue  # Series names are metadata, not point coordinates.
        counts[name] = counts.get(name, 0) + 1
        part = name if sum(_local(c) == name for c in element) == 1 else f"{name}[{counts[name]-1}]"
        before = len(fields)
        visit(node, [part])
        if preserve_unknown and len(fields) == before and name not in _SERIES_METADATA:
            fields.append({"name": name, "path": part, "source": _xml_property(node),
                           "points": [], "status": "unavailable"})
    return fields


def _bind_fields(series, axes):
    """Bind only unique declared group axes; never use axis XML order."""
    ids = series["axisIds"]
    unique_ids = {axis_id for axis_id in ids if axis_id is not None and
                  sum(a["id"] == axis_id for a in axes) == 1}
    linked = [axis for axis in axes if axis["id"] in unique_ids]
    unresolved = len(unique_ids) != len(ids)
    for field in series["dataFields"]:
        name = field["name"] if field["path"] == field["name"] else None
        if name == "cat":
            candidates = [a for a in linked if a["type"] in {"catAx", "dateAx"}]
        elif name == "val":
            candidates = [a for a in linked if a["type"] == "valAx"]
        elif name in {"xVal", "yVal"}:
            positions = {"b", "t"} if name == "xVal" else {"l", "r"}
            candidates = [a for a in linked if a["type"] == "valAx" and a["position"] in positions]
        else:
            candidates = []
        field["axisIds"] = [candidates[0]["id"]] if len(candidates) == 1 else []
        field["axisBindingStatus"] = ("parsed" if len(candidates) == 1 else
                                       "unresolved" if name in {"cat", "val", "xVal", "yVal"} and ids else "not_declared")
        unresolved |= field["axisBindingStatus"] == "unresolved"
    depth = [a["id"] for a in linked if a["type"] == "serAx"]
    series["nameAxisIds"] = depth
    return unresolved or len(depth) > 1


def _compatibility_points(fields):
    """Keep the previous public points view; dataFields is the lossless view."""
    by_path = {field["path"]: field for field in fields}
    category = {p["index"]: p["value"] for p in by_path.get("cat", {}).get("points") or []}
    values = by_path.get("val", by_path.get("yVal", {}))
    points = [{"index": p["index"], "category": category.get(p["index"]),
               "value": p["value"] if p["status"] == "parsed" else "미확인"}
              for p in values.get("points") or []]
    if "xVal" in by_path:
        xs = {p["index"]: p["value"] if p["status"] == "parsed" else "미확인"
              for p in by_path["xVal"]["points"]}
        for point in points:
            point["x"] = xs.get(point["index"], "미확인")
        present = {p["index"] for p in points}
        points.extend({"index": index, "category": None, "x": value, "value": "미확인"}
                      for index, value in xs.items() if index not in present)
    return points


def parse_chart_xml(xml):
    if not isinstance(xml, str) or len(xml) > 2_000_000 or "<!DOCTYPE" in xml.upper() or "<!ENTITY" in xml.upper():
        return {"dataStatus": "unavailable"}
    try:
        root = ET.fromstring(xml)
    except (ET.ParseError, ValueError):
        return {"dataStatus": "unavailable"}
    metadata = _xml_metadata(root)
    series, groups, incomplete = [], [], False
    plot = root.find(".//c:plotArea", NS)
    if plot is not None:
        for chart in plot:
            name = chart.tag.rsplit("}", 1)[-1]
            if not name.endswith("Chart"):
                continue
            group = {"name": name, "namespace": chart.tag[1:].partition("}")[0] if chart.tag.startswith("{") else "",
                     "attributes": dict(chart.attrib),
                     "properties": [_xml_property(node) for node in chart if node.tag != f"{{{NS['c']}}}ser"]}
            group["dataFields"] = _data_fields(chart, skip={"ser"})
            incomplete |= any(f["status"] != "parsed" for f in group["dataFields"])
            groups.append(group)
            for item in chart.findall("c:ser", NS):
                label = item.findtext("c:tx/c:v", default="", namespaces=NS)
                if not label:
                    label = item.findtext("c:tx/c:strRef/c:strCache/c:pt/c:v", default="", namespaces=NS)
                fields = _data_fields(item, preserve_unknown=True)
                points = _compatibility_points(fields)
                if not points:
                    incomplete = True
                if len({p["index"] for p in points}) != len(points) or any(not str(p["index"]).isdigit() for p in points):
                    incomplete = True
                parsed_series = {"name": label, "points": points, "chartType": name,
                               "chartGroupIndex": len(groups) - 1,
                               "numberFormat": next((f.get("numberFormat") for f in fields if f["path"] in {"val", "yVal"}), None),
                               "axisIds": [axis.get("val") for axis in chart.findall("c:axId", NS)],
                               "dataFields": fields}
                if _bind_fields(parsed_series, metadata["axes"]):
                    metadata["metadataStatus"] = "partial"
                incomplete |= any(f["status"] != "parsed" for f in fields)
                # Coordinate fields in the same series must have matching indices.
                coordinate_sets = [{p["index"] for ps in ([level["points"] for level in f["levels"]]
                                                         if "levels" in f else [f["points"]]) for p in ps}
                                   for f in fields if f["path"] in _PLOT_FIELDS]
                if coordinate_sets and any(indices != coordinate_sets[0] for indices in coordinate_sets):
                    incomplete = True
                series.append(parsed_series)
    labels_complete = bool(series) and all(s.get("name") and any(
        f["path"] in {"cat", "xVal"} and f["status"] == "parsed" for f in s["dataFields"]) for s in series)
    if any(s.get("numberFormat") for s in series):
        metadata["metadataFields"]["units"] = "parsed"
    metadata["metadataFields"]["labels"] = "parsed" if labels_complete else "partial"
    if not labels_complete:
        metadata["metadataStatus"] = "partial"
    return {**metadata, "chartType": ",".join(dict.fromkeys(g["name"] for g in groups)) or "unknown",
            "chartGroups": groups, "series": series,
            "dataStatus": "partial" if incomplete else "parsed" if series else "unavailable"}


def _axis_names(chart):
    """Local references hide arbitrary IDs without losing shared/secondary axes."""
    axes = chart.get("axes") or []
    xy = any("x" in p for s in chart.get("series") or [] for p in s.get("points") or [])
    roles = [("X축" if a.get("position") in {"b", "t"} else
              "Y축" if a.get("position") in {"l", "r"} else a.get("type") or "축")
             if xy and a.get("type") == "valAx" else a.get("type") or "축" for a in axes]
    counts = {role: roles.count(role) for role in set(roles)}
    seen, result = {}, {}
    for axis, role in zip(axes, roles):
        seen[role] = seen.get(role, 0) + 1
        name = role + (str(seen[role]) if counts[role] > 1 else "")
        if axis.get("id") is not None:
            result[axis["id"]] = name
    return result


def _meaningful_format(value):
    return bool(value and str(value).strip().lower() != "general")


def chart_metadata_text(chart):
    kind = str(chart.get("chartType") or "unknown")
    title = str(chart.get("title") or "")
    label = "차트 종류" if chart.get("chartGroups") else "차트 종류(파서 값)"
    lines = [f"{label}: {kind}"] if kind != "unknown" else []
    groups = chart.get("chartGroups") or []
    # Rendering options remain in chartGroups, outside retrieval text.
    for i, group in enumerate(groups):
        prefix = f"그룹 {i+1} ({group['name']})" if len(groups) > 1 else group["name"]
        if len(groups) > 1:
            lines.append(prefix)
    if title:
        lines.append(f"제목: {title}")
    else:
        status = (chart.get("metadataFields") or {}).get("title")
        lines.append("제목: 없음" if status == "not_present" else "제목: 미확인")
    has_fields = any("dataFields" in series for series in chart.get("series") or [])
    for name in ["xAxis", "yAxis"]:
        axis = chart.get(name) or {}
        if axis.get("label") and not has_fields:
            lines.append(f"{'X' if name == 'xAxis' else 'Y'}축: {axis['label']}")
    axis_names = _axis_names(chart)
    axes = chart.get("axes") or []
    for axis in axes:
        identity = _axis_label(chart, axis)
        if axis.get("labelStatus") == "unavailable":
            lines.append(f"{axis_names.get(axis.get('id'), '축')} 제목: 미확인")
        if _meaningful_format(axis.get("numberFormat")):
            lines.append(f"{identity} 숫자 표시 형식: {axis['numberFormat']}")
        unit = axis.get("displayUnits") or {}
        if unit:
            lines.append(f"{identity} 표시 단위: " + "; ".join(
                f"{key}={value}" for key, value in unit.items() if value is not None and value != ""))
    if (not axes and not any((chart.get(n) or {}).get("label") for n in ["xAxis", "yAxis"])
            and (chart.get("metadataFields") or {}).get("axes") != "not_present"):
        lines.append("축: 미확인")
    for i, series in enumerate(chart.get("series") or []):
        if any(v not in axis_names for v in series.get("axisIds") or []):
            lines.append(f"{series.get('name') or i+1}의 축 연결: 미확인")
        if _meaningful_format(series.get("numberFormat")):
            lines.append(f"{series.get('name') or i+1} 숫자 표시 형식: {series['numberFormat']}")
    if chart.get("metadataStatus") != "parsed":
        lines.append("차트 의미 정보 추출 미완료 — 수치만으로 항목의 의미·단위를 단정하지 말 것")
    return "\n".join(lines)


def _has_chart_heading(chart):
    return bool(chart.get("title") or any(a.get("label") for a in chart.get("axes") or [])
                or any((chart.get(name) or {}).get("label") for name in ["xAxis", "yAxis"]))


def _table_row(values):
    return "| " + " | ".join(str(v).replace("\\", "\\\\").replace("|", "\\|")
                              .replace("\r", "").replace("\n", "<br>") for v in values) + " |"


def _axis_label(chart, axis):
    reference = _axis_names(chart).get(axis.get("id"), axis.get("type") or "축")
    label = axis.get("label")
    if label:
        duplicates = sum(a.get("label") == label for a in chart.get("axes") or [])
        return f"{label} ({reference})" if duplicates > 1 else label
    return reference.removesuffix("축") if reference in {"X축", "Y축"} else reference


def _series_label(chart, series, index):
    name = series.get("name") or f"계열 {index+1} (이름 미확인)"
    if sum(s.get("name") == name for s in chart.get("series") or []) > 1:
        name += f" (계열 {index+1})"
    if len(chart.get("chartGroups") or []) > 1:
        name += f" ({series.get('chartType') or '그룹 미확인'})"
    if series.get("nameAxisIds"):
        axes = {a["id"]: a for a in chart.get("axes") or []}
        name += " (" + "; ".join(_axis_label(chart, axes.get(v, {})) for v in series["nameAxisIds"]) + ")"
    return name


def _field_header(chart, field):
    axes = {a["id"]: a for a in chart.get("axes") or []}
    refs = field.get("axisIds") or []
    # A declared heading belongs in the column itself, without separate axis
    # definitions. Unknown headings/roles keep the actual source field name.
    if len(refs) == 1 and refs[0] in axes and (axes[refs[0]].get("label") or field["path"] in {"xVal", "yVal"}):
        header = _axis_label(chart, axes[refs[0]])
    else:
        header = field["path"]
        if len(refs) == 1 and len(chart.get("axes") or []) > 2:
            header += " (" + _axis_label(chart, axes.get(refs[0], {})) + ")"
    if field.get("axisBindingStatus") == "unresolved":
        header += " (축 연결 미확인)"
    return header


def _field_columns(chart, series, index):
    columns = []
    label = _series_label(chart, series, index)
    for field in series["dataFields"]:
        header = _field_header(chart, field)
        shared_role = field["path"] in {"cat", "xVal"}
        if not shared_role:
            header = f"{label} {header}"
        levels = field.get("levels")
        sets = [(f"/level[{level['index']}]", level["points"]) for level in levels] if levels is not None else [("", field["points"])]
        for suffix, points in sets:
            columns.append({"header": header + suffix, "key": field["path"] + suffix,
                            "points": points, "field": field, "shared_role": shared_role,
                            "primary": "/" not in field["path"]})
    return columns


def _indexed_table(columns):
    indices = list(dict.fromkeys(p["index"] for column in columns for p in column["points"]))
    maps = [{p["index"]: p for p in column["points"]} for column in columns]
    lines = [_table_row([column["header"] for column in columns]), _table_row(["---"] * len(columns))]
    for key in indices:
        lines.append(_table_row([mapping[key]["value"] if key in mapping and mapping[key]["value"] is not None else "미기재" for mapping in maps]))
    return "\n".join(lines)


def _merged_field_table(chart, series):
    """Share only proven identical categories/X; keep every measure column.

    All fields (not just Y) must match shape, indices, group and axis bindings.
    This also preserves bubble size, extra coordinates and depth series names.
    """
    if len(series) < 2 or chart.get("dataStatus") != "parsed":
        return None
    if any(not s.get("name") or "dataFields" not in s for s in series):
        return None
    if len({s["name"] for s in series}) != len(series):
        return None
    if any(s.get("axisIds") != series[0].get("axisIds") or
           s.get("chartGroupIndex") != series[0].get("chartGroupIndex") for s in series):
        return None
    sets = [_field_columns(chart, s, i) for i, s in enumerate(series)]
    if not sets[0] or any(len(cols) != len(sets[0]) for cols in sets):
        return None
    keys = {p["index"] for p in sets[0][0]["points"]}
    if not keys:
        return None
    for cols in sets:
        for column, reference in zip(cols, sets[0]):
            field, original = column["field"], reference["field"]
            if not column["primary"] or field["status"] != "parsed" or field.get("axisBindingStatus") == "unresolved":
                return None
            if column["key"] != reference["key"] or any(field.get(k) != original.get(k) for k in ["axisIds", "sourceType", "axisBindingStatus"]):
                return None
            formats = [f.get("numberFormat") if _meaningful_format(f.get("numberFormat")) else None for f in [field, original]]
            if formats[0] != formats[1]:
                return None
            points = column["points"]
            if len(points) != len(keys) or {p["index"] for p in points} != keys:
                return None
            if any(not str(p["index"]).isdigit() or p["status"] != "parsed" for p in points):
                return None
    shared = []
    for i, column in enumerate(sets[0]):
        if not column["shared_role"]:
            continue
        reference = {p["index"]: p["value"] for p in column["points"]}
        if any({p["index"]: p["value"] for p in cols[i]["points"]} != reference for cols in sets[1:]):
            return None
        shared.append(i)
    if not shared:
        return None
    columns = [sets[0][i] for i in shared] + [c for cols in sets for i, c in enumerate(cols) if i not in shared]
    formats = [f"{c['header']} 숫자 표시 형식: {c['field']['numberFormat']}" for c in columns
               if _meaningful_format(c["field"].get("numberFormat"))]
    return "\n".join(formats + [_indexed_table(columns)])


def _field_data_text(chart, series, index):
    lines = []
    for field in series["dataFields"]:
        label = _field_header(chart, field)
        if _meaningful_format(field.get("numberFormat")):
            lines.append(f"{label} 숫자 표시 형식: {field['numberFormat']}")
        if field["status"] != "parsed":
            lines.append(f"{label}: 데이터 추출 미완료 (원문 구조는 메타데이터에 보존)")
    columns = _field_columns(chart, series, index)
    main = [c for c in columns if c["primary"]]
    separate = [c for c in columns if not c["primary"]]
    if any(len({p["index"] for p in c["points"]}) != len(c["points"]) or
           any(not str(p["index"]).isdigit() for p in c["points"]) for c in main):
        separate = columns
        main = []
        lines.append("항목 연결 미확인 — 필드별로 따로 표시")
    if main:
        lines.append(_indexed_table(main))
    for column in separate:
        lines.extend([_table_row([column["header"]]), _table_row(["---"])])
        lines.extend(_table_row([p["value"] if p["value"] is not None else "미기재"]) for p in column["points"])
    return "\n".join(lines)


def chart_data_text(chart):
    lines = []
    for i, group in enumerate(chart.get("chartGroups") or []):
        if group.get("dataFields"):
            lines.append(_field_data_text(chart, {"name": f"그룹 {i+1} ({group['name']})",
                                                  "dataFields": group["dataFields"]}, i))
    table = chart.get("dataTable")
    if table:
        columns = table.get("columnLabels") or []
        rows = table.get("rowLabels") or []
        for i, cells in enumerate(table.get("cells") or []):
            label = rows[i] if i < len(rows) and rows[i] else f"행 {i+1} (이름 미확인)"
            parts = []
            for j, cell in enumerate(cells):
                column = columns[j] if j < len(columns) and columns[j] else f"열 {j+1} (이름 미확인)"
                value = cell.get("value")
                parts.append(f"{column}={'빈 셀' if value is None else value}")
            lines.append(f"{label}: " + "; ".join(parts))
    merged = _merged_field_table(chart, chart.get("series") or []) if not table else None
    if merged:
        lines.append(merged)
    for i, series in enumerate([] if merged else chart.get("series") or []):
        if "dataFields" in series:
            lines.append(_field_data_text(chart, series, i))
            continue
        label = series.get("name") or f"계열 {i+1} (이름 미확인)"
        points = series.get("points")
        if points is None:
            categories = series.get("categories") or chart.get("categories") or []
            points = [{"category": categories[j] if j < len(categories) else None,
                       "index": str(j), "value": value} for j, value in enumerate(series.get("values") or [])]
        if points:
            lines.append(f"{label}: " + "; ".join(
                f"X={p['x']}, Y={p['value']}" if "x" in p else
                f"{p.get('category') or '항목 (이름 미확인)'}={p['value']}" for p in points))
    if chart.get("dataStatus") in {"unavailable", "partial"}:
        lines.append("차트 원문 추출 미완료")
    if chart.get("dataStatus") == "parsed_unverified":
        lines.append("구형 차트 파서 추출값 — 원본 대조 미검증")
    return "\n".join(lines) or "차트 원문 추출 미완료"


def chart_original_text(chart):
    return chart_metadata_text(chart) + "\n" + chart_data_text(chart)
