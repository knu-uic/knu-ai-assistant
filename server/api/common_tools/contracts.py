"""Shared document tool guidance, independent of school search contracts."""
DETAIL_DESCRIPTION = (
    "Read the original text or table for a missing or conflicting fact, or when the user asks for the original. "
    "Pass the relevant search hit's source_ref for its page or block, or its table_ref as source_ref for its matched table rows. "
    "If the relevant attachment is already located, pass its file_ref and page_start directly. "
    "Use scope=attachments without file_ref to find an unknown file. Select scope=attachment or scope=document for explicit full reads. "
    "If a fact remains unresolved after the read, use next_arguments only when the remaining range can answer it; "
    "otherwise search for the missing fact or read another relevant location. Use spreadsheets_query for Excel cells."
)
