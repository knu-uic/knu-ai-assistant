-- Rebuild the view because it exposes the content table's columns.
DROP VIEW published_content;
ALTER TABLE content DROP COLUMN preserve_forever;
CREATE VIEW published_content AS SELECT n.* FROM content n;
