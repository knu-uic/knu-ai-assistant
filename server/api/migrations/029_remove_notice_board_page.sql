-- Board list positions move whenever posts are added. Notice identity/resume uses URL only.
-- Attachment document page/slide provenance is independent and remains unchanged.
UPDATE crawl_url_state SET checkpoint=checkpoint-'_crawl_page' WHERE checkpoint ? '_crawl_page';
ALTER TABLE crawl_url_state DROP COLUMN IF EXISTS page_number;
