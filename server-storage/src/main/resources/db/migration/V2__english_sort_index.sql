-- Browsing a library sorted by title on an English server (see SortCollation); the Czech index stays for Czech servers.
CREATE INDEX item_browse_en_idx ON item (library_id, sort_title COLLATE "en-x-icu", id) WHERE (parent_id IS NULL);
