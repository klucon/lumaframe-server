-- Photo backup from phones: photos and videos uploaded by the mobile app into a photo
-- library of the user. The content hash prevents duplicates (the same photo from two phones or after reinstalling).
CREATE TABLE phone_backup (
    id bigint GENERATED ALWAYS AS IDENTITY,
    user_id bigint NOT NULL,
    library_id bigint NOT NULL,
    sha256 text NOT NULL,
    path text NOT NULL,
    size_bytes bigint NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT phone_backup_pkey PRIMARY KEY (id),
    CONSTRAINT phone_backup_user_id_fkey FOREIGN KEY (user_id) REFERENCES user_account(id) ON DELETE CASCADE,
    CONSTRAINT phone_backup_library_id_fkey FOREIGN KEY (library_id) REFERENCES library(id) ON DELETE CASCADE,
    CONSTRAINT phone_backup_sha256_check CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    CONSTRAINT phone_backup_user_sha_key UNIQUE (user_id, sha256)
);
