-- Collected documents are immediately readable; editorial drafts only stage edits.
-- Keep shared read views so all search, page and attachment paths use the same source.
CREATE OR REPLACE VIEW published_content AS SELECT n.* FROM content n;
CREATE OR REPLACE VIEW published_attachment_asset AS SELECT a.* FROM content_asset a;
