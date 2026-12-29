-- Requests for films and series from household members: the administrator approves, rejects or marks them done.
CREATE TABLE media_request (
    id bigint GENERATED ALWAYS AS IDENTITY,
    user_id bigint NOT NULL,
    profile_id bigint,
    kind text NOT NULL,
    title text NOT NULL,
    year integer,
    tmdb_id text,
    note text,
    status text DEFAULT 'open' NOT NULL,
    answer text,
    item_id bigint,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT media_request_pkey PRIMARY KEY (id),
    CONSTRAINT media_request_kind_check CHECK (kind = ANY (ARRAY['movie'::text, 'series'::text])),
    CONSTRAINT media_request_status_check CHECK (status = ANY (ARRAY['open'::text, 'approved'::text, 'rejected'::text, 'done'::text])),
    CONSTRAINT media_request_user_id_fkey FOREIGN KEY (user_id) REFERENCES user_account(id) ON DELETE CASCADE,
    CONSTRAINT media_request_profile_id_fkey FOREIGN KEY (profile_id) REFERENCES user_profile(id) ON DELETE CASCADE,
    CONSTRAINT media_request_item_id_fkey FOREIGN KEY (item_id) REFERENCES item(id) ON DELETE SET NULL
);
CREATE INDEX media_request_user_idx ON media_request (user_id);
CREATE INDEX media_request_status_idx ON media_request (status);
