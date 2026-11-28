"""MS-OGRAPH records, deliberately separate from Excel BIFF and HWP.

Microsoft MS-OGRAPH (2016-09-14): §§2.2.1.8 (series references exclude
the first cell), 2.4.18 BRAI, .46/.47 exclusions, .58 Label, .70 Number,
.73 Orient, .89 Series, .91 SeriesText, .93 SerToCrt, 2.5.27 strings.
https://officeprotocoldoc.z19.web.core.windows.net/files/MS-OGRAPH/%5BMS-OGRAPH%5D-160914.pdf
No chart rendering, formula execution, statistics or inferred business labels.
"""
import math
import struct

TYPES = {0x1017: "Bar", 0x1018: "Line", 0x1019: "Pie", 0x101A: "Area",
         0x101B: "Scatter", 0x103E: "Radar", 0x103F: "Surf",
         0x1040: "RadarArea", 0x1061: "BopPop"}


def _u16(data, offset=0):
    return struct.unpack_from("<H", data, offset)[0]


def _string(data, offset):
    count, flags = data[offset:offset + 2]
    width = 2 if flags & 1 else 1
    raw = data[offset + 2:offset + 2 + count * width]
    if flags & ~1 or len(raw) != count * width:
        raise ValueError("Invalid MS-OGRAPH string")
    return raw.decode("utf-16-le" if width == 2 else "latin-1")


def parse_graph(data):
    result = {"schema": "ms_ograph", "chartType": "", "title": "", "axes": [],
              "series": [], "issues": [], "metadataStatus": "partial", "dataStatus": "unavailable"}
    def issue(code, path="Workbook"):
        result["issues"].append({"code": code, "path": str(path)})
    if not isinstance(data, bytes) or len(data) > 2_000_000:
        issue("invalid_graph_input")
        return result
    try:
        records, offset = [], 0
        while offset < len(data):
            sid, size = struct.unpack_from("<HH", data, offset)
            end = offset + 4 + size
            if end > len(data):
                raise ValueError("Truncated record")
            records.append((sid, data[offset + 4:end]))
            offset = end
        if not records or records[0][0] != 0x0809 or _u16(records[0][1]) != 0x0680:
            raise ValueError("Not MS-OGRAPH BOF")
        if sum(sid == 0x0809 and _u16(raw, 2) == 0x8000 for sid, raw in records) != 1:
            raise ValueError("Expected one chart sheet")
        cells, groups, raw_series = {}, [], []
        included = {"rows": None, "cols": None}
        orientation = None
        stack, pending = [], None
        in_datasheet = False
        chart_count = 0
        for sid, raw in records:
            owner = stack[-1] if stack else None
            if sid == 0x1052:  # BOFDatasheet; cell records only here.
                in_datasheet = True
            elif sid == 0x1002:
                in_datasheet = False
                chart_count += 1
            if in_datasheet:
                if sid == 0x1055:  # Orient
                    if len(raw) != 6 or raw[0] not in (0, 1):
                        raise ValueError("Invalid Orient")
                    orientation = bool(raw[0])
                    result["orientation"] = {"fSeriesInRows": raw[0], "rowSeriesX": _u16(raw, 1), "colSeriesX": _u16(raw, 3)}
                elif sid in (0x1053, 0x1054):
                    if len(raw) % 4:
                        raise ValueError("Invalid exclusion intervals")
                    values = [_u16(raw, i) for i in range(0, len(raw), 2)]
                    if values != sorted(set(values)) or any(v > 4000 for v in values):
                        raise ValueError("Invalid exclusion range")
                    included["rows" if sid == 0x1053 else "cols"] = values
                elif sid in (0x0001, 0x0003, 0x0004):  # Blank, Number, Label
                    row, col = _u16(raw), _u16(raw, 2)
                    if row > 3999 or col > 3999 or (row, col) in cells:
                        raise ValueError("Invalid/duplicate datasheet cell")
                    if sid == 0x0003:
                        if len(raw) != 15:
                            raise ValueError("Invalid Number")
                        value = struct.unpack_from("<d", raw, 7)[0]
                        if not math.isfinite(value):
                            raise ValueError("Invalid numeric cell")
                        value = repr(value)
                    elif sid == 0x0004:
                        value = _string(raw, 7)
                    else:
                        value = None
                    cells[row, col] = {"value": value, "numberFormatId": _u16(raw, 5),
                                       "cellType": {1: "Blank", 3: "Number", 4: "Label"}[sid]}
            if sid == 0x1003:  # Series, with a scoped collection of four AI refs.
                if len(raw) != 12:
                    raise ValueError("Invalid Series")
                item = {"kind": "series", "counts": [_u16(raw, i) for i in (4, 6, 10)],
                        "refs": {}, "name": "", "group": None}
                raw_series.append(item)
                pending = item
            elif sid == 0x1014:  # ChartFormat -> CRT group
                pending = {"kind": "group", "type": None}
                groups.append(pending)
            elif sid == 0x1025:  # Text -> ATTACHEDLABEL
                pending = {"kind": "text", "text": ""}
            elif sid == 0x1033:  # Begin
                stack.append(pending or owner or {"kind": "other"})
                pending = None
                if len(stack) > 100:
                    raise ValueError("Graph nesting limit")
            elif sid == 0x1034:  # End
                if not stack:
                    raise ValueError("Unmatched End")
                stack.pop()
                pending = None
            elif sid in TYPES and owner and owner["kind"] == "group":
                owner["type"] = TYPES[sid]
            elif sid == 0x1051 and owner and owner["kind"] == "series":
                if len(raw) != 8 or raw[0] > 3 or raw[1] > 2 or raw[0] in owner["refs"]:
                    raise ValueError("Invalid/duplicate BRAI")
                owner["lastRef"] = raw[0]
                owner["refs"][raw[0]] = {"referenceType": raw[1], "rowcol": _u16(raw, 6),
                                           "formatId": _u16(raw, 4), "unlinkedFormat": bool(_u16(raw, 2) & 1)}
            elif sid == 0x100D and owner:
                text = _string(raw, 2)
                if owner["kind"] == "series" and owner.get("lastRef") == 0:
                    owner["name"] = text
                elif owner["kind"] == "text":
                    owner["text"] = text
            elif sid == 0x1045 and owner and owner["kind"] == "series":
                owner["group"] = _u16(raw)
            elif sid == 0x104a and owner and owner["kind"] == "series":
                owner["parentSeries"] = _u16(raw)
            elif sid == 0x104b and owner and owner["kind"] == "series":
                if len(raw) != 28 or raw[0] > 4 or raw[10] > 1 or raw[11] > 1:
                    raise ValueError("Invalid SerAuxTrend")
                intercept = None if _u16(raw, 8) == 0xffff else struct.unpack_from("<d", raw, 2)[0]
                forecast, backcast = struct.unpack_from("<dd", raw, 12)
                if not all(math.isfinite(v) for v in (forecast, backcast)) or intercept is not None and not math.isfinite(intercept):
                    raise ValueError("Nonfinite trendline setting")
                owner["trendline"] = {"record":"SerAuxTrend", "regt":raw[0], "ordUser":raw[1],
                    "numIntercept":intercept, "fEquation":bool(raw[10]), "fRSquared":bool(raw[11]),
                    "numForecast":forecast, "numBackcast":backcast}
            elif sid == 0x1027 and owner and owner["kind"] == "text":
                link = _u16(raw)
                if link == 1:
                    result["title"] = owner["text"]
                elif link in (2, 3, 7) and owner["text"]:
                    result["axes"].append({"label": owner["text"], "objectLink": link})
        if stack or chart_count != 1 or orientation is None or any(v is None for v in included.values()):
            raise ValueError("Incomplete graph structure")
        result["exclusionIntervals"] = included
        result["chartType"] = ",".join(dict.fromkeys(g["type"] for g in groups if g["type"]))
        def selected(values):
            return [v for start, end in zip(values[::2], values[1::2]) for v in range(max(1, start), end)]
        def is_included(value, changes):
            return any(start <= value < end for start, end in zip(changes[::2], changes[1::2]))
        varying = selected(included["cols" if orientation else "rows"])
        result["auxiliarySeries"] = []
        for source in raw_series:
            group_id = source["group"]
            if group_id is None:
                if "trendline" in source and 1 <= source.get("parentSeries", 0) <= len(raw_series):
                    result["auxiliarySeries"].append({"name":source["name"], "parentSeries":source["parentSeries"], **source["trendline"]})
                else:
                    issue("unsupported_auxiliary_series")
                continue
            chart_type = groups[group_id]["type"] if group_id < len(groups) else None
            item = {"name": source["name"], "chartType": chart_type, "axisIds": [], "fields": []}
            if not chart_type:
                issue("unresolved_chart_group", group_id)
            for ref_id, role, declared in [(2, "xVal" if chart_type == "Scatter" else "cat", source["counts"][0]),
                                           (1, "yVal" if chart_type == "Scatter" else "val", source["counts"][1])]:
                ref = source["refs"].get(ref_id)
                if not ref:
                    issue("missing_series_reference", role)
                    continue
                if declared > 3999 or declared != len(varying):
                    issue("invalid_series_count", declared)
                field = {"role": role, "sourceType": "graphRowColumn", **ref,
                         "seriesDeclaredCount": declared, "levels": [{"declaredCount": len(varying), "points": []}]}
                if ref["referenceType"] == 0:
                    field["sourceType"] = "automatic"
                    if role != "cat":
                        issue("unsupported_automatic_dimension", role)
                else:
                    if ref["rowcol"] > 3999:
                        issue("invalid_reference", role)
                    for v in varying:
                        row, col = (ref["rowcol"], v) if orientation else (v, ref["rowcol"])
                        cell = cells.get((row, col), {"value": None, "cellType": "Blank"})
                        if ref_id == 1 and cell["value"] is not None and cell["cellType"] != "Number":
                            issue("invalid_numeric_dimension", role)
                        field["levels"][0]["points"].append({"index": str(v), **cell,
                            "cellState": "blank" if cell["value"] is None else "value",
                            "sourceCell": {"row": row, "column": col}})
                if ref_id == 1:
                    item["visibility"] = "included" if is_included(ref["rowcol"], included["rows" if orientation else "cols"]) else "excluded"
                item["fields"].append(field)
            if source["counts"][2]:
                # Retain an explicit failure until bubble references are verified.
                issue("unsupported_bubble_dimension")
            result["series"].append(item)
        has_values = any(p["value"] is not None for s in result["series"] for f in s["fields"]
                         if f["role"] in {"val", "yVal"} for level in f["levels"] for p in level["points"])
        result["dataStatus"] = "partial" if has_values and result["issues"] else "parsed" if has_values else "unavailable"
    except (ValueError, IndexError, struct.error, UnicodeError, TypeError) as exc:
        issue("invalid_graph_records", str(exc))
        result["dataStatus"] = "partial" if result["series"] else "unavailable"
    return result
