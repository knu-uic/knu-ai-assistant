"""Administrator revisions; publish text, provenance and vectors atomically."""
import copy
import hashlib
import json

from psycopg.rows import dict_row
from psycopg.types.json import Jsonb
from fastapi import HTTPException

from api.editorial import DocumentEdit, NoticeMetadataEdit, editable_asset, normalize_saved_notice_metadata
from notice_metadata import legacy_audience, stored_audience, audience_rows, with_source_department
from db import documents


def _load(conn, content_id, *, lock=False):
    row = conn.execute("SELECT n.*,s.department AS _source_department,s.name AS _source_name FROM content n JOIN source s USING(source_id) WHERE n.content_id=%s" + (' FOR UPDATE OF n' if lock else ''),
                       (content_id,)).fetchone()
    if not row: raise HTTPException(404, '자료를 찾을 수 없습니다.')
    assets = conn.execute('SELECT * FROM content_asset WHERE content_id=%s ORDER BY order_idx,asset_id', (content_id,)).fetchall()
    state = conn.execute('SELECT * FROM content_editorial WHERE content_id=%s', (content_id,)).fetchone()
    row['_notice_metadata'] = None
    if row['content_type']=='notice':
        periods = conn.execute("""SELECT kind,starts_on::text,ends_on::text,source_text,inferred_year
            FROM notice_period WHERE notice_id=%s""", (content_id,)).fetchall()
        audiences = conn.execute('SELECT kind,value,source_text FROM notice_target WHERE notice_id=%s ORDER BY order_idx,target_id', (content_id,)).fetchall()
        row['_notice_metadata'] = {'posted_at':str(row['posted_at']) if row['posted_at'] else None,
            'periods':periods, 'audiences':audiences,
            'audience':stored_audience((row['extra'] or {})['notice_audience']).model_dump() if (row['extra'] or {}).get('notice_audience') is not None else legacy_audience(audiences).model_dump()}
        row['_notice_metadata']['audience'] = with_source_department(row['_notice_metadata']['audience'],row['_source_department'],row['_source_name']).model_dump()
        row['_notice_metadata']['audiences'] = audience_rows(row['_notice_metadata']['audience'])
    return row, assets, state


def _source_token(row, assets):
    value=[str(row['updated_at']),row['title'],row['content'],row['body_content'],row['extra'],row['_notice_metadata'],
           [(a['asset_id'],a['extracted_text'],a['extra']) for a in assets]]
    return hashlib.sha256(json.dumps(value,ensure_ascii=False,sort_keys=True,default=str).encode()).hexdigest()


def _asset_document(asset):
    from office_engine.blocks import normalize
    return normalize(asset['extra']['document'])


def _snapshot(row, assets):
    from office_engine.blocks import normalize
    from extractors.source_document import build_document
    stored=(row.get('extra') or {}).get('document')
    return {'notice_metadata':copy.deepcopy(row['_notice_metadata']),'title':row['title'],'summary':row['summary'] or '',
            'body_document':normalize(stored) if stored else build_document(row.get('body_content') or row['content']),
            'assets':[{'id':a['asset_id'],'filename':a['filename'],'document':_asset_document(a)} for a in assets if editable_asset(a)],
            'curriculum':copy.deepcopy((row['extra'] or {}).get('curriculum')),
            'original_content':row['content'],'original_extra':row['extra']}


def _editor_view(draft,document_type):
    from office_engine.editor_blocks import to_editor
    from office_engine.blocks import render
    value=copy.deepcopy(draft)
    if document_type!='notice':value.pop('notice_metadata',None)
    if document_type=='curriculum':value['summary']=''
    value['body_editor']=to_editor(value['body_document']);value['body_preview']=render(value['body_document'])
    for item in value['assets']:item['editor']=to_editor(item['document']);item['preview']=render(item['document'])
    return value


def get_editorial(content_id):
    with documents.sync_pool.connection() as connection, connection.cursor(row_factory=dict_row) as conn:
        row, assets, state = _load(conn, content_id)
        draft = copy.deepcopy(state['draft']) if state else _snapshot(row, assets)
        document_type='curriculum' if (row['extra'] or {}).get('retrieval_mode')=='curriculum_sql' else row['content_type']
        if document_type=='notice':
            draft.setdefault('notice_metadata', copy.deepcopy(row['_notice_metadata']))
            metadata = draft['notice_metadata'] = normalize_saved_notice_metadata(draft['notice_metadata'])
            metadata['audience'] = stored_audience(metadata['audience']).model_dump() if metadata.get('audience') is not None else legacy_audience(metadata.get('audiences')).model_dump()
            metadata['audience'] = with_source_department(metadata['audience'],row['_source_department'],row['_source_name']).model_dump()
            metadata['audiences'] = audience_rows(metadata['audience'])
        return {'document_type':document_type,'source_department':row['_source_department'],'source_token':_source_token(row,assets),'content_id':content_id,'version':state['version'] if state else 0,
                'status':state['status'] if state else 'unmodified',
                'published_version':state['published_version'] if state else None,
                'draft':_editor_view(draft,document_type), 'original':_editor_view(copy.deepcopy(state['original']),document_type) if state else _editor_view(draft,document_type), 'revisions':conn.execute('SELECT version,action,created_at FROM content_editorial_revision WHERE content_id=%s ORDER BY revision_id DESC LIMIT 20',(content_id,)).fetchall()}


def save_draft(content_id, edit: DocumentEdit):
    value = edit.model_dump(mode='json', exclude={'version','source_token'})
    from office_engine.editor_blocks import from_editor
    with documents.sync_pool.connection() as connection, connection.cursor(row_factory=dict_row) as conn:
        row, assets, state = _load(conn, content_id, lock=True)
        if row['content_type']!='notice':
            if edit.notice_metadata is not None:raise HTTPException(422,'공지 대상·일정은 공지 문서에만 저장할 수 있습니다.')
            value['notice_metadata']=None
        else:
            if value['notice_metadata'] is None:
                value['notice_metadata'] = copy.deepcopy((state['draft'].get('notice_metadata') if state else None) or row['_notice_metadata'])
                old_metadata = normalize_saved_notice_metadata(value['notice_metadata'])
                if old_metadata.get('audience') is not None:
                    old_metadata['audience'] = stored_audience(old_metadata['audience']).model_dump()
                value['notice_metadata'] = NoticeMetadataEdit.model_validate(old_metadata).model_dump(mode='json')
            value['notice_metadata']['audience'] = with_source_department(value['notice_metadata']['audience'],row['_source_department'],row['_source_name']).model_dump()
            value['notice_metadata']['audiences'] = audience_rows(value['notice_metadata']['audience'])
        if (row['extra'] or {}).get('retrieval_mode')=='curriculum_sql':value['summary']=''
        elif edit.curriculum is not None:raise HTTPException(422,'적용 입학연도는 교과과정 문서에만 저장할 수 있습니다.')
        source=copy.deepcopy(state['draft']) if state else _snapshot(row,assets)
        try:
            value['body_document']=from_editor(value.pop('body_editor'),source['body_document'])
            originals={a['id']:a['document'] for a in source['assets']}
            for item in value['assets']:item['document']=from_editor(item.pop('editor'),originals[item['id']])
        except (ValueError,KeyError,TypeError) as error:raise HTTPException(422,str(error)) from error
        current = state['version'] if state else 0
        if _source_token(row,assets) != edit.source_token:
            raise HTTPException(409, '편집 중 추출 원문이 변경됐습니다. 다시 불러오세요.')
        if current != edit.version: raise HTTPException(409, '다른 창에서 수정됐습니다. 다시 불러오세요.')
        if (row['extra'] or {}).get('retrieval_mode') == 'curriculum_sql' and not value['curriculum']:
            raise HTTPException(422, '교육과정의 적용 입학연도를 확인하세요.')
        expected = {a['asset_id'] for a in assets if editable_asset(a)}
        supplied = [a['id'] for a in value['assets']]
        if len(supplied) != len(set(supplied)) or set(supplied) != expected:
            raise HTTPException(422, '편집 가능한 첨부 목록이 변경됐습니다. 다시 불러오세요.')
        conn.execute('''INSERT INTO content_editorial(content_id,version,original,draft)
            VALUES (%s,1,%s,%s) ON CONFLICT(content_id) DO UPDATE
            SET version=content_editorial.version+1,status='draft',draft=EXCLUDED.draft,updated_at=now()''',
            (content_id,Jsonb(_snapshot(row,assets)),Jsonb(value)))
        conn.execute("INSERT INTO content_editorial_revision(content_id,version,action,payload) VALUES (%s,%s,'save',%s)",
                     (content_id,current+1,Jsonb(value)))
    return get_editorial(content_id)


def publish(content_id, version):
    from api.runtime_settings import load_settings
    from embedding.embed import embed_document_chunks
    from embedding.datasets import ensure_dataset
    from extractors.source_document import build_document
    from parsers.table_representations import representations
    with documents.sync_pool.connection() as connection, connection.cursor(row_factory=dict_row) as conn:
        row, assets, state = _load(conn,content_id)
        if not state or state['version'] != version: raise HTTPException(409,'먼저 초안을 저장하고 최신 버전으로 변경을 반영하세요.')
        draft = copy.deepcopy(state['draft'])
        extra = copy.deepcopy(row['extra'] or {})
        source_token = _source_token(row,assets)
    is_curriculum = extra.get('retrieval_mode') == 'curriculum_sql'
    if row['content_type']=='notice' and draft.get('notice_metadata') is not None:
        draft['notice_metadata'] = normalize_saved_notice_metadata(draft['notice_metadata'])
        if draft['notice_metadata'].get('audience') is not None:
            draft['notice_metadata']['audience'] = stored_audience(draft['notice_metadata']['audience']).model_dump()
        draft['notice_metadata'] = NoticeMetadataEdit.model_validate(draft['notice_metadata']).model_dump(mode='json')
        draft['notice_metadata']['audience'] = with_source_department(draft['notice_metadata']['audience'],row['_source_department'],row['_source_name']).model_dump()
        draft['notice_metadata']['audiences'] = audience_rows(draft['notice_metadata']['audience'])
        extra['notice_audience'] = draft['notice_metadata']['audience']
    if row['content_type']!='notice':
        draft['notice_metadata']=None;extra.pop('notice_audience',None)
    from office_engine.blocks import normalize,render,build
    edited={a['id']:normalize(a['document']) for a in draft['assets']}
    attachments=[];asset_documents=edited
    for asset in assets:
        if asset['asset_id'] not in edited:continue
        document=edited[asset['asset_id']]
        attachments.append({'name':asset['filename'] or asset['kind'],'text':document['text'],'document':document})
    body=draft['body_document'];body_text=body['text']
    extra['document']=body
    content=body_text+''.join('\n\n[첨부파일: '+a['name']+']\n'+a['text'] for a in attachments)
    if is_curriculum:
        item = extra['curriculum']
        item.update(draft['curriculum'])
        item.update(document=body,markdown=body_text,range_status='resolved',range_conflicts=[],range_source='admin_verified',
                    range_basis='관리자가 원본을 확인하고 수정한 적용 입학연도',
                    table_representations=representations(render(body),page_number=item.get('page_number'),source_kind='admin_verified'))
        start,end=item['admission_year_start'],item['admission_year_end']
        item['applicable_years']=list(range(start,end+1)) if end is not None else []
        item['label_source']='admin'
        item['range_end_evidence']=[]
        item['year_label']=str(start) if start==end else f'{start}~{end}' if end else f'{start}부터'
        # Other stored ranges are checked under a transaction-wide lock below.
    settings = copy.deepcopy(load_settings()['embedding']) if not is_curriculum else None
    chunks = [] if is_curriculum else embed_document_chunks(draft['title'],body,attachments)
    if settings and load_settings()['embedding'] != settings:
        raise HTTPException(409,'임베딩 생성 중 설정이 변경됐습니다. 다시 게시하세요.')
    if any(part.get('error') for chunk in chunks if len(chunk)>5 for part in chunk[5].get('_search_segments',[])):
        raise HTTPException(503,'임베딩 생성에 실패했습니다. 초안은 보존했고 기존 게시본은 변경하지 않았습니다.')
    dataset_id = ensure_dataset(settings,status='ready') if settings else None
    with documents.sync_pool.connection() as connection:
        with connection.cursor(row_factory=dict_row) as conn:
            # Serializes curriculum changes, preventing two overlapping ranges from racing.
            conn.execute('SELECT pg_advisory_xact_lock(126349)')
            current, _assets, current_state = _load(conn,content_id,lock=True)
            if current_state['version'] != version or _source_token(current,_assets) != source_token:
                raise HTTPException(409,'변경 반영 중 자료가 변경됐습니다. 다시 불러오세요.')
            if settings and load_settings()['embedding'] != settings:
                raise HTTPException(409,'임베딩 설정이 바뀌었습니다. 다시 게시하세요.')
            if is_curriculum:
                conflict=conn.execute('''SELECT n.content_id FROM published_content n JOIN source s USING(source_id)
                    WHERE n.content_id<>%s AND n.extra->>'retrieval_mode'='curriculum_sql'
                    AND NOT (COALESCE(n.extra->>'source_pdf_url','')=%s AND COALESCE(n.extra->>'source_sha256','')=%s)
                    AND n.archived_at IS NULL AND s.department=(SELECT department FROM source WHERE source_id=%s)
                    AND COALESCE(n.extra->'curriculum'->>'admission_type','freshman')=%s
                    AND (n.extra->'curriculum'->>'admission_year_start')::int <= %s
                    AND COALESCE((n.extra->'curriculum'->>'admission_year_end')::int,2200)>=%s LIMIT 1''',
                    (content_id,extra.get('source_pdf_url',''),extra.get('source_sha256',''),row['source_id'],item['admission_type'],end or 2200,start)).fetchone()
                if conflict: raise HTTPException(409,f"저장된 교육과정 {conflict['content_id']}와 입학연도가 겹칩니다. 범위를 확인하세요.")
            conn.execute('''UPDATE content SET title=%s,summary=%s,body_content=%s,content=%s,
                content_sha256=%s,extra=%s,updated_at=now() WHERE content_id=%s''',
                (draft['title'],None if is_curriculum else draft['summary'],body_text,content,hashlib.sha256(content.encode()).hexdigest(),Jsonb(extra),content_id))
            metadata = draft.get('notice_metadata')
            if metadata is not None:
                conn.execute('UPDATE content SET posted_at=%s WHERE content_id=%s', (metadata['posted_at'],content_id))
                documents._replace_periods(conn,content_id,metadata['periods'])
                documents._replace_audiences(conn,content_id,metadata['audiences'])
            for aid, text in edited.items():
                conn.execute("UPDATE content_asset SET extracted_text=%s,extra=jsonb_set(COALESCE(extra,'{}'),'{document}',%s) WHERE asset_id=%s AND content_id=%s",
                             (text['text'],Jsonb(asset_documents[aid]),aid,content_id))
            # All old datasets must lose stale source chunks. Active vectors are replaced in this same transaction.
            conn.execute('DELETE FROM content_chunk WHERE content_id=%s',(content_id,))
            conn.execute("UPDATE embedding_dataset SET status='stale',updated_at=now() WHERE embedding_dataset_id<>%s",(dataset_id or -1,))
            if not is_curriculum:
                documents.insert_chunks(content_id,chunks,connection=connection,embedding=settings,dataset_id=dataset_id)
            conn.execute("UPDATE content_editorial SET status='published',published_version=version,published_at=now() WHERE content_id=%s",(content_id,))
            conn.execute("INSERT INTO content_editorial_revision(content_id,version,action,payload) VALUES (%s,%s,'publish',%s)",
                         (content_id,version,Jsonb(draft)))
    return get_editorial(content_id)
