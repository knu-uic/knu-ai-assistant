# Native HWP/HWPX reader

One rhwp Rust core reads both original formats, including nested tables, group
pictures, captions and text boxes. It emits ordered JSON and extracted binary
assets. It does not export HWPX, PDF or Office documents. Python has no rhwp
wrapper or syhwp dependency.

The bridge's `src/legacy_chart.rs` directly reads the typed data matrix of a
supported VtChart v6 / VtDataGrid v1 OLE chart. It preserves row/column labels,
signed integers, finite doubles, empty cells, and source byte offsets. It does
not infer a visual chart's axes, series arrangement, title or type. Unsupported
versions/references/layouts fail closed. Extracted chart values do not use the
upstream pattern-based legacy chart parser (upstream layout may still invoke it
internally); the pinned upstream source remains unmodified. `encoding_rs`
was already part of the rhwp dependency tree and is reused to validate labels.

본 제품은 (주)한글과컴퓨터의 글 문서 파일(.hwp) 공개 문서를 참고하여 개발하였습니다.
Reference: [Hancom chart format revision 1.2](https://cdn.hancom.com/link/docs/한글문서파일형식_차트_revision1.2.pdf).

Production notice ingestion uses `extractors/hwp_native.py`. Stored content is
Markdown with embedded HTML tables, retaining native rowspan/colspan, nested
tables and inline images. Native locations/IDs stay in `document.blocks`
metadata, not search content. The existing HWP-only `hwp_charts.py` data adapter
supplies chart values; no new binary/XML parser is introduced here. Generated
image descriptions have separate provenance and remain at their source slot.
Tables, figures and charts remain atomic parent chunks; the existing search
projection builds header/value inputs linked to those parents. Table-cell
image fills are emitted from rhwp's
`Cell.border_fill_id -> BorderFill.fill.image.bin_data_id` references, including
their cell locations. BMP/TIFF image inputs use lossless PNG transport while the
original bytes remain stored. The library's layout pages remain computed and
unverified. Existing stored notices are not rewritten by this code change.

Table search views separate header rows from data rows: the first data row is
not automatically repeated as header context. Explicit leading column headers
are combined; a simple unmerged leading source row is marked as a candidate,
while ambiguous form/merged headers retain positional text. Source cell
identities collapse horizontal merge copies in search text, without merging
distinct cells that happen to contain equal text. Rowspan values still recur
in each data row. A value spanning named columns carries all affected headers
and an explicit merge annotation, rather than claiming independent values.
The full source HTML is unchanged; row-window HTML retains clipped row/column
spans. Nested tables have independent
row views and local IDs linked to their enclosing table; parent source chunks
keep the complete original HTML. Only search views split at complete rows on
the byte budget/provider limit. An oversized single row remains an explicit
embedding failure, not truncated source text.

`hwp_structured.py` remains available for historical audit tools/tests only.
The chart data adapter reads OOXML titles, axis headings/IDs/positions, number formats,
display units, legend settings and original series/category names. Original
chart group names/options are preserved without translated chart
kind labels. Retrieval text omits cosmetic settings, arbitrary axis IDs and the
General number format; the structured metadata and original binary keep them.
Local axis/group references retain combined/secondary-axis relationships.
Series data is discovered from OOXML numeric/string/reference/cache containers,
not a list of chart kinds. `dataFields` preserves source paths, formulas, raw
strings, point indices, multilevel category levels and field-to-axis bindings.
Retrieval uses source headings and series names in table columns, omitting
standalone axis/series definitions, the index column and redundant source/type
suffixes. Matching categories/X are shared only when every field's shape,
indices, group, bindings and meaningful number format agree. Every series keeps
all measure columns (including bubbleSize and extra coordinates), even when the
values are equal. Otherwise tables stay separate. Original indices still join
fields and remain in structured metadata; it does not flatten levels or infer Z from a 3D chart kind.
A declared serAx links to the series name. Auxiliary data retains its own path
and index scope. barDir/grouping/scatterStyle/sizeRep also stay in raw metadata.
Uncached, malformed, duplicate-index or unsupported data/extension payloads
require review. Missing/ambiguous axis links require metadata review. The old
`points` view is retained for compatibility; `dataFields` drives retrieval.
Empty or formatting-only titles are absent, not extraction failures;
unresolved title references remain unavailable. These changes live in the Python
adapter, not in the pinned upstream source or native executable. Numeric values
and metadata have separate extraction statuses. A supported legacy matrix with
unreadable headings/units is preserved as data requiring metadata/context review;
it is not reported as a fully accepted chart. Adjacent source paragraphs and
captions stay at their original positions and accompany split retrieval chunks.
OOXML field reference: [Microsoft Open XML CategoryAxis](https://learn.microsoft.com/en-us/dotnet/api/documentformat.openxml.drawing.charts.categoryaxis?view=openxml-3.0.1),
[DisplayUnits](https://learn.microsoft.com/en-us/dotnet/api/documentformat.openxml.drawing.charts.displayunits?view=openxml-3.0.1).

Build with Python 3.12+ and Rust 1.93.1:

```sh
python prepare.py
cargo test --locked
```

The built `build/knu-hwp-reader` executable is bundled with the API source. Rust
is a build dependency only. Each document runs in a short-lived subprocess;
Python limits concurrent reader processes with a process lock. No persistent
full Python/Pydantic document cache is constructed.

`upstream.tar.gz` contains the unmodified source snapshot from MIT-licensed
[rhwp v0.7.17](https://github.com/edwardkim/rhwp/tree/v0.7.17), commit
`03351190ec35436e58cbfee0aa9278a8fdc04a59`. See `LICENSE.rhwp`.
It was produced with `git archive COMMIT Cargo.toml Cargo.lock LICENSE src
saved/blank2010.hwp examples/pr599_png_gateway.rs | gzip -n`. `prepare.py` checks
its SHA256. Pin changes require rebuilding the snapshot, updating its checksum,
refreshing Cargo.lock and repeating the real-document regressions.

The upstream layout API calculates page positions. `page_basis=rhwp_layout`
means computed layout, not verified Hancom pagination. The adapter records
section, host paragraph, control/cell/group paths and character ranges. Nested
blocks conservatively inherit the host paragraph's page range; they do not
receive guessed per-cell pages. Raw text is read before layout and passed into
layout without the `from_bytes` field-text normalization.
