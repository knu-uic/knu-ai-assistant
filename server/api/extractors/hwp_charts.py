"""HWP chart bindings; source-format-independent fields live in chart_fields."""
from extractors.chart_fields import (NS, parse_chart_xml, chart_original_text,
    chart_metadata_text, chart_data_text, _has_chart_heading)


def resolve_charts(native, walk_blocks):
    binaries = {b["binaryId"]: b for b in native.get("binaries") or [] if "binaryId" in b}
    for block in walk_blocks(native["blocks"]):
        if block.get("type") == "embedded_object":
            binary = binaries.get(block.get("binaryId"), {})
            payload = binary.get("chart")
            if not payload:
                block["dataStatus"] = "unavailable"
                continue
            block["type"] = "chart"
            block["sourceFormat"] = payload.get("sourceFormat")
            if payload.get("sourceFormat") == "ooxml":
                block.update(parse_chart_xml(payload.get("xml")))
            else:
                block.update(payload.get("data") or {})
                block["dataStatus"] = payload.get("dataStatus", "unavailable")
            if payload.get("reviewReason"):
                block["dataReviewReason"] = payload["reviewReason"]
        if block.get("type") == "chart":
            block["originalText"] = chart_original_text(block)
    # The original XML remains in the preserved binary; don't duplicate it in JSON.
    for binary in binaries.values():
        if binary.get("chart"):
            binary["chart"].pop("xml", None)


def prepare_chart_contexts(blocks, digest):
    """Attach source context for retrieval without relocating saved paragraphs.

    Only immediate siblings in the same cell/section/page scope qualify. An
    adjacent paragraph is context, never a fabricated chart title or unit.
    """
    def visit(items):
        for i, block in enumerate(items):
            for cell in block.get("cells") or []:
                visit(cell.get("blocks") or [])
            if block.get("type") != "chart":
                continue
            block.setdefault("metadataStatus", "partial" if any(block.get(k) for k in ["title", "xAxis", "yAxis", "legend"]) else "unavailable")
            # Missing source headings are not extraction failures. Keep source
            # context even when a readable chart has no title or axis title.
            block["contextStatus"] = ("heading_present_unverified" if _has_chart_heading(block)
                                      else "heading_not_present" if block["metadataStatus"] == "parsed"
                                      else "requires_context")
            context = {"id": f"{digest[:16]}:chart:{len(contexts)}", "metadataText": chart_metadata_text(block),
                       "dataStatus": block.get("dataStatus", "unavailable"), "metadataStatus": block["metadataStatus"],
                       "contextStatus": block["contextStatus"]}
            source = block.get("source") or {}
            for neighbour in items[i+1:i+17]:
                loc = neighbour.get("source") or {}
                path, anchor = loc.get("path") or [], source.get("path") or []
                if neighbour.get("type") != "paragraph" or path[:len(anchor)] != anchor or len(path) <= len(anchor) or path[len(anchor)].get("kind") != "caption":
                    break
                context.setdefault("captions", []).append({"text": str(neighbour.get("text") or "")[:800], "source_location": loc})
            for key, index in [("before", i-1), ("after", i+1)]:
                if not 0 <= index < len(items):
                    continue
                neighbour = items[index]
                loc = neighbour.get("source") or {}
                if neighbour.get("type") != "paragraph" or loc.get("section_index") != source.get("section_index"):
                    continue
                scopes = {"header", "footer", "footnote", "endnote", "hidden_comment", "text_box"}
                if [p for p in loc.get("path") or [] if p.get("kind") in scopes] != [p for p in source.get("path") or [] if p.get("kind") in scopes]:
                    continue
                if key == "after" and context.get("captions"):
                    continue
                if loc.get("page_start") != source.get("page_start") or loc.get("page_end") != source.get("page_end"):
                    continue
                context[key] = {"text": str(neighbour.get("text") or "")[:800], "source_location": loc}
            block["chartContext"] = context
            contexts.append(context)
    contexts = []
    visit(blocks)
    return contexts
