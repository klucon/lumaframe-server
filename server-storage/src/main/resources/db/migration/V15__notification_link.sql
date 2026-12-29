-- Big test 27. 12. 2026: where a notification leads. A download of an add-on leads to the library it downloads into
-- (sorted by date added), a failed download to the page of the add-on.
ALTER TABLE notification ADD COLUMN library_id BIGINT REFERENCES library (id) ON DELETE SET NULL;
ALTER TABLE notification ADD COLUMN extension_id TEXT;
