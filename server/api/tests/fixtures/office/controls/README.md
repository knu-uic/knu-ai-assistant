# Independent Office controls

OOXML fixtures were authored using python-docx/python-pptx/openpyxl, then paired binary controls were converted using LibreOffice. Native XLS/PPT and typed XLS/XLSX were authored with the previous Apache POI fixture generators before the runtime migration. These files are test data only; production and tests do not require POI to read them.

The shared-engine write tests create fresh documents separately. Source cache 999 in fixture.xls/xlsx is deliberately stale; it must remain 999 in typed queries.
