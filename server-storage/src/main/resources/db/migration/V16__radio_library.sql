-- Big test 28. 12. 2026: internet radio is its own library type (stations from radio add-ons), not part of live TV.
ALTER TABLE library DROP CONSTRAINT library_type_check;
ALTER TABLE library ADD CONSTRAINT library_type_check CHECK (type IN ('movies', 'shows', 'mixed', 'music', 'audiobooks', 'podcasts', 'photos', 'books', 'comics', 'musicvideos', 'videos', 'vod', 'livetv', 'radio'));
