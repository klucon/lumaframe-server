-- Own virtual TV channels: a non-stop programme from the profile's libraries, optionally one library and one genre.
CREATE TABLE virtual_channel (
    id bigint GENERATED ALWAYS AS IDENTITY,
    user_id bigint NOT NULL,
    profile_id bigint,
    name text NOT NULL,
    library_id bigint,
    genre text,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT virtual_channel_pkey PRIMARY KEY (id),
    CONSTRAINT virtual_channel_user_id_fkey FOREIGN KEY (user_id) REFERENCES user_account(id) ON DELETE CASCADE,
    CONSTRAINT virtual_channel_profile_id_fkey FOREIGN KEY (profile_id) REFERENCES user_profile(id) ON DELETE CASCADE,
    CONSTRAINT virtual_channel_library_id_fkey FOREIGN KEY (library_id) REFERENCES library(id) ON DELETE CASCADE
);
CREATE INDEX virtual_channel_owner_idx ON virtual_channel (user_id, COALESCE(profile_id, (0)::bigint));
