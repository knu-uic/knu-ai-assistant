Native Office regression inputs

sources.json records upstream pinned URLs, SHA-256 hashes and each input's purpose.
Apache POI and Apache Tika fixtures are retained without format conversion.
Upstream projects: https://github.com/apache/poi and https://github.com/apache/tika

native-graph-carrier.doc is a constructed test input, not an independent
Word-authored chart example. One ObjectPool storage in word_with_embeded.doc
was replaced by the unchanged MSGraph storage from testMSChart-govdocs-428996.ppt.
The chart data was not reconstructed from our decoder's output.

The tests check actual series/category/value fields, original storage references,
remaining sibling objects, inline order and atomic chunk/source spans.

testWORD_2006ml.doc is an independent Apache Tika DOC with Excel.Chart.8,
not a constructed carrier. Its native chart sheet has no drawing patriarch.
37625.ppt is an independent Apache POI fixture with eight MS-OGRAPH charts.
odf-chart.doc contains a native ODF chart package without a located HWPF EMBED
field: the data is decoded into unlocated metadata with a placement warning,
and is not appended at a guessed body position.
odf-chart.ppt verifies the same native ODF storage at an explicit slide shape.
42474-2.ppt and bug60345_suba.ppt verify native BIFF caches and the active sheet
of embedded workbooks, without repeating charts from other workbook sheets.
42520.ppt verifies MS-OGRAPH trendline settings separately from observed values.
