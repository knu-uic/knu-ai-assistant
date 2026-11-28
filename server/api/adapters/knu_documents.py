"""KNU publication/DB policy adapter for the shared document service."""
from db.documents import get_stored_document
from db.attachment_sources import attachment_document_id, load_attachment
from db.page_crops import save
from db.pool import sync_pool
from db.assets import verify, payload


class KnuDocumentProvider:
    @staticmethod
    def key(value):
        if not value.isdecimal() or int(value)<1:raise ValueError('올바른 KNU 자료 참조가 아닙니다.')
        return int(value)

    def document(self,key):return get_stored_document(self.key(key))
    def file(self,key):return load_attachment(self.key(key))
    def file_document_key(self,key):return attachment_document_id(self.key(key))
    def save_crop(self,source,page,pixels,metadata):return save(source,page,pixels,metadata)

    def image(self,key):
        aid=self.key(key)
        with sync_pool.connection() as conn:
            row=conn.execute('''SELECT b.data,b.sha256,b.size_bytes,a.storage_path,a.mime_type,a.filename
                FROM content_asset a JOIN published_content n USING(content_id)
                LEFT JOIN content_asset_blob b USING(asset_id) WHERE a.asset_id=%s''',(aid,)).fetchone()
        if not row or not str(row[4]).startswith('image/'):
            raise ValueError('공개된 이미지가 없습니다.')
        raw,digest,size,path,mime,label=row
        if raw is None:
            stored=payload({'storage_path':path}) if path else None
            if stored is None:raise ValueError('이미지 원본이 없습니다.')
            raw=stored[0]
        else:raw=verify(raw,digest,size)
        return bytes(raw),mime,label

    def image_reference(self,key,label):
        aid=self.key(key)
        return {'asset_id':aid,'reference':f'[그림:{aid}]','label':label,'url':f'/api/notice-assets/{aid}/content'}
