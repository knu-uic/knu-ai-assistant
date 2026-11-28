"""Deterministic calculations over original cells, never over retrieved chunks."""

from db.attachment_sources import load_attachment, excel_sources
from extractors.excel_cells import read_sheet_names



def workbook_catalog(attachment_ids):
    """A compact map for matched workbooks; columns remain an explicit inspect."""
    result = []
    for source in excel_sources(sorted(set(attachment_ids))):
        entry = dict(source)
        try:
            original = load_attachment(source['attachment_id'])
            names = read_sheet_names(original['data'], original['filename'])
            entry.update(status='ok', sheet_names=names, sheet_count=len(names))
        except Exception:
            entry.update(status='unavailable', sheet_names=None, sheet_count=None,
                         message='시트 목록을 읽지 못했습니다. 엑셀 구조 조회로 다시 확인하세요.')
        entry.update(inspect_tool='spreadsheets_query',
                     inspect_arguments={'file_ref': f"knu:file:{source['attachment_id']}", 'action': 'inspect'})
        result.append(entry)
    return result
