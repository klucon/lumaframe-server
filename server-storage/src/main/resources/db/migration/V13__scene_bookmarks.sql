-- Scene bookmarks (#199 in the TV client): own bookmarks of places in films and episodes with a note, for each user
-- and profile; the preview comes from the file at the position. Synchronised between all devices of the account.
CREATE TABLE scene_bookmark (
    id bigint GENERATED ALWAYS AS IDENTITY,
    user_id bigint NOT NULL,
    profile_id bigint,
    item_id bigint NOT NULL,
    file_id bigint,
    position_ms bigint NOT NULL,
    note text DEFAULT '' NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT scene_bookmark_pkey PRIMARY KEY (id),
    CONSTRAINT scene_bookmark_user_id_fkey FOREIGN KEY (user_id) REFERENCES user_account(id) ON DELETE CASCADE,
    CONSTRAINT scene_bookmark_profile_id_fkey FOREIGN KEY (profile_id) REFERENCES user_profile(id) ON DELETE CASCADE,
    CONSTRAINT scene_bookmark_item_id_fkey FOREIGN KEY (item_id) REFERENCES item(id) ON DELETE CASCADE,
    CONSTRAINT scene_bookmark_file_id_fkey FOREIGN KEY (file_id) REFERENCES media_file(id) ON DELETE SET NULL,
    CONSTRAINT scene_bookmark_position_check CHECK (position_ms >= 0),
    CONSTRAINT scene_bookmark_note_check CHECK (length(note) <= 200)
);
CREATE INDEX scene_bookmark_owner_idx ON scene_bookmark (user_id, item_id);
