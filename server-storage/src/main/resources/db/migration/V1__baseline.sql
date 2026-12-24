-- SPDX-License-Identifier: AGPL-3.0-or-later
-- Copyright (C) 2026 Ondřej Klučka
-- Lumaframe Server database schema (baseline). Later changes go into new migrations (V2, V3, …);
-- a released migration is never edited.

-- Items of download add-ons (e.g. watched channels): settings, enabled state and the last result.
CREATE TABLE addon_item (
    id bigint GENERATED ALWAYS AS IDENTITY,
    extension_id text NOT NULL,
    "position" integer DEFAULT 0 NOT NULL,
    enabled boolean DEFAULT true NOT NULL,
    item_values jsonb DEFAULT '{}'::jsonb NOT NULL,
    last_run timestamp with time zone,
    last_ok boolean,
    last_message text,
    last_count integer,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT addon_item_pkey PRIMARY KEY (id)
);
CREATE INDEX addon_item_extension_idx ON addon_item (extension_id, "position", id);

-- A moved title (another library, a renamed folder) is a deletion and a new item for the scanner: the user data of the deleted item is set aside and returned when the same file or title appears again.
CREATE TABLE detached_item (
    item_id bigint NOT NULL,
    kind text NOT NULL,
    container boolean NOT NULL,
    season integer,
    episode integer,
    files text[] NOT NULL,
    ids text[] NOT NULL,
    detached_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT detached_item_pkey PRIMARY KEY (item_id)
);

-- Add-on state: enabled, order, libraries, settings (secrets encrypted).
CREATE TABLE extension (
    id text NOT NULL,
    enabled boolean DEFAULT false NOT NULL,
    "position" integer DEFAULT 100 NOT NULL,
    settings jsonb DEFAULT '{}'::jsonb NOT NULL,
    secrets jsonb DEFAULT '{}'::jsonb NOT NULL,
    library_ids bigint[],
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT extension_pkey PRIMARY KEY (id)
);

-- Add-on log (the last events per add-on).
CREATE TABLE extension_event (
    id bigint GENERATED ALWAYS AS IDENTITY,
    extension_id text NOT NULL,
    at timestamp with time zone DEFAULT now() NOT NULL,
    level text NOT NULL,
    message text NOT NULL,
    code text,
    params jsonb DEFAULT '{}'::jsonb NOT NULL,
    CONSTRAINT extension_event_level_check CHECK (level IN ('info', 'error')),
    CONSTRAINT extension_event_pkey PRIMARY KEY (id)
);
CREATE INDEX extension_event_at_idx ON extension_event (at);
CREATE INDEX extension_event_idx ON extension_event (extension_id, id DESC);

-- Add-on catalog sources (HTTPS URLs) with the last valid content.
CREATE TABLE extension_source (
    id bigint GENERATED ALWAYS AS IDENTITY,
    url text NOT NULL,
    name text,
    content text,
    fetched_at timestamp with time zone,
    error text,
    added_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT extension_source_pkey PRIMARY KEY (id),
    CONSTRAINT extension_source_url_key UNIQUE (url)
);

-- Background job queue: no Redis, survives a server restart.
CREATE TABLE job (
    id bigint GENERATED ALWAYS AS IDENTITY,
    type text NOT NULL,
    payload jsonb DEFAULT '{}'::jsonb NOT NULL,
    state text DEFAULT 'queued' NOT NULL,
    priority integer DEFAULT 0 NOT NULL,
    attempts integer DEFAULT 0 NOT NULL,
    max_attempts integer DEFAULT 3 NOT NULL,
    run_at timestamp with time zone DEFAULT now() NOT NULL,
    locked_by text,
    locked_at timestamp with time zone,
    last_error text,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    finished_at timestamp with time zone,
    CONSTRAINT job_max_attempts_check CHECK ((max_attempts > 0)),
    CONSTRAINT job_state_check CHECK (state IN ('queued', 'running', 'done', 'failed')),
    CONSTRAINT job_pkey PRIMARY KEY (id)
);
CREATE INDEX job_ready_idx ON job (priority DESC, id) WHERE (state = 'queued'::text);
CREATE INDEX job_running_idx ON job (locked_at) WHERE (state = 'running'::text);

-- Libraries created in the wizard or the administration.
CREATE TABLE library (
    id bigint GENERATED ALWAYS AS IDENTITY,
    name text NOT NULL,
    type text NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    metadata_language text,
    CONSTRAINT library_name_check CHECK (((length(name) >= 1) AND (length(name) <= 100))),
    CONSTRAINT library_type_check CHECK (type IN ('movies', 'shows', 'mixed', 'music', 'audiobooks', 'podcasts', 'photos', 'books', 'comics', 'musicvideos', 'videos', 'vod', 'livetv')),
    CONSTRAINT library_pkey PRIMARY KEY (id)
);
CREATE UNIQUE INDEX library_name_idx ON library (lower(name));

-- Folders (roots) of a library, including the optional inbox folder.
CREATE TABLE library_folder (
    library_id bigint NOT NULL,
    path text NOT NULL,
    inbox boolean DEFAULT false NOT NULL,
    CONSTRAINT library_folder_path_key UNIQUE (path),
    CONSTRAINT library_folder_library_id_fkey FOREIGN KEY (library_id) REFERENCES library(id) ON DELETE CASCADE
);
CREATE UNIQUE INDEX library_folder_inbox_idx ON library_folder (library_id) WHERE inbox;

-- Library scans: state, progress and result.
CREATE TABLE library_scan (
    id bigint GENERATED ALWAYS AS IDENTITY,
    library_id bigint NOT NULL,
    state text DEFAULT 'queued' NOT NULL,
    files_seen integer DEFAULT 0 NOT NULL,
    items_found integer DEFAULT 0 NOT NULL,
    items_removed integer DEFAULT 0 NOT NULL,
    error text,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    started_at timestamp with time zone,
    finished_at timestamp with time zone,
    paths text[],
    findings jsonb,
    CONSTRAINT library_scan_state_check CHECK (state IN ('queued', 'running', 'done', 'failed')),
    CONSTRAINT library_scan_pkey PRIMARY KEY (id),
    CONSTRAINT library_scan_library_id_fkey FOREIGN KEY (library_id) REFERENCES library(id) ON DELETE CASCADE
);
CREATE INDEX library_scan_finished_idx ON library_scan (finished_at);
CREATE INDEX library_scan_latest_idx ON library_scan (library_id, id DESC);

-- Provider categories of live TV channels.
CREATE TABLE live_category (
    addon_id text NOT NULL,
    category_id text NOT NULL,
    name text NOT NULL,
    enabled boolean DEFAULT false NOT NULL,
    custom_name text,
    "position" integer,
    seen_at timestamp with time zone DEFAULT now() NOT NULL,
    missing boolean DEFAULT false NOT NULL,
    CONSTRAINT live_category_pkey PRIMARY KEY (addon_id, category_id)
);

-- Custom live TV categories, shared by the whole server.
CREATE TABLE live_group (
    id bigint GENERATED ALWAYS AS IDENTITY,
    name text NOT NULL,
    "position" integer DEFAULT 0 NOT NULL,
    CONSTRAINT live_group_name_check CHECK ((name <> '')),
    CONSTRAINT live_group_pkey PRIMARY KEY (id)
);
CREATE UNIQUE INDEX live_group_name ON live_group (lower(name));

-- Channels in guide sources (XMLTV) for manual selection in the administration.
CREATE TABLE live_guide_channel (
    id text NOT NULL,
    name text NOT NULL,
    source integer NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT live_guide_channel_pkey PRIMARY KEY (id)
);

-- TV guide programmes.
CREATE TABLE live_programme (
    epg_id text NOT NULL,
    start_at timestamp with time zone NOT NULL,
    stop_at timestamp with time zone NOT NULL,
    title text NOT NULL,
    description text,
    subtitle text,
    category text,
    episode text,
    year integer,
    CONSTRAINT live_programme_pkey PRIMARY KEY (epg_id, start_at)
);
CREATE INDEX live_programme_stop_at_idx ON live_programme (stop_at);
CREATE INDEX live_programme_stop_idx ON live_programme (epg_id, stop_at);

-- Sign-in attempts for limiting password guessing (by IP and by user name).
CREATE TABLE login_attempt (
    id bigint GENERATED ALWAYS AS IDENTITY,
    ip text NOT NULL,
    username text NOT NULL,
    success boolean NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT login_attempt_pkey PRIMARY KEY (id)
);
CREATE INDEX login_attempt_ip_idx ON login_attempt (ip, created_at);
CREATE INDEX login_attempt_user_idx ON login_attempt (lower(username), created_at);

-- Ongoing problems: notified only at the start, again only after being resolved and recurring.
CREATE TABLE notification_problem (
    problem_key text NOT NULL,
    since timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT notification_problem_pkey PRIMARY KEY (problem_key)
);

-- People known to the server (by provider ID): photo, biography, birth and death.
CREATE TABLE person (
    id bigint GENERATED ALWAYS AS IDENTITY,
    provider text NOT NULL,
    provider_id text NOT NULL,
    name text NOT NULL,
    profile_url text,
    photo_path text,
    birthday date,
    deathday date,
    birthplace text,
    biography text,
    known_for text,
    gender smallint,
    language text,
    details_at timestamp with time zone,
    bio_language text,
    bio_source text,
    bio_url text,
    CONSTRAINT person_pkey PRIMARY KEY (id),
    CONSTRAINT person_provider_provider_id_key UNIQUE (provider, provider_id)
);
CREATE INDEX person_name_idx ON person (lower(name));

-- The full filmography of a person from the provider, including titles outside the library; cached for 7 days.
CREATE TABLE person_filmography (
    person_id bigint NOT NULL,
    language text NOT NULL,
    entries jsonb NOT NULL,
    fetched_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT person_filmography_pkey PRIMARY KEY (person_id),
    CONSTRAINT person_filmography_person_id_fkey FOREIGN KEY (person_id) REFERENCES person(id) ON DELETE CASCADE
);

-- Renaming and filing by templates: a plan with a preview, a permanent log of every operation, undo.
CREATE TABLE rename_plan (
    id bigint GENERATED ALWAYS AS IDENTITY,
    library_id bigint NOT NULL,
    status text DEFAULT 'planned' NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    applied_at timestamp with time zone,
    undone_at timestamp with time zone,
    auto boolean DEFAULT false NOT NULL,
    CONSTRAINT rename_plan_status_check CHECK (status IN ('planned', 'applied', 'partial', 'undone', 'discarded')),
    CONSTRAINT rename_plan_pkey PRIMARY KEY (id),
    CONSTRAINT rename_plan_library_id_fkey FOREIGN KEY (library_id) REFERENCES library(id) ON DELETE CASCADE
);

-- Scheduled server tasks with an adjustable schedule.
CREATE TABLE scheduled_task (
    task_key text NOT NULL,
    enabled boolean DEFAULT true NOT NULL,
    schedule text NOT NULL,
    last_start timestamp with time zone,
    last_end timestamp with time zone,
    last_ok boolean,
    last_message text,
    days integer,
    last_code text,
    last_params jsonb DEFAULT '{}'::jsonb NOT NULL,
    CONSTRAINT scheduled_task_days_check CHECK (((days >= 1) AND (days <= 365))),
    CONSTRAINT scheduled_task_pkey PRIMARY KEY (task_key)
);

-- History of scheduled task runs.
CREATE TABLE scheduled_task_run (
    id bigint GENERATED ALWAYS AS IDENTITY,
    task_key text NOT NULL,
    started_at timestamp with time zone NOT NULL,
    ended_at timestamp with time zone NOT NULL,
    ok boolean NOT NULL,
    message text,
    code text,
    params jsonb DEFAULT '{}'::jsonb NOT NULL,
    CONSTRAINT scheduled_task_run_pkey PRIMARY KEY (id),
    CONSTRAINT scheduled_task_run_task_key_fkey FOREIGN KEY (task_key) REFERENCES scheduled_task(task_key) ON DELETE CASCADE
);
CREATE INDEX scheduled_task_run_idx ON scheduled_task_run (task_key, started_at DESC);

-- Server events for the Server status page (start, installations, problems). Texts of events, add-on log entries and
-- task runs: code + params select a translated template in the client, message is the English fallback.
CREATE TABLE server_event (
    id bigint GENERATED ALWAYS AS IDENTITY,
    at timestamp with time zone DEFAULT now() NOT NULL,
    kind text NOT NULL,
    level text NOT NULL,
    message text NOT NULL,
    code text,
    params jsonb DEFAULT '{}'::jsonb NOT NULL,
    CONSTRAINT server_event_kind_check CHECK (kind IN ('server', 'addon', 'playback')),
    CONSTRAINT server_event_level_check CHECK (level IN ('info', 'error')),
    CONSTRAINT server_event_pkey PRIMARY KEY (id)
);
CREATE INDEX server_event_at_idx ON server_event (at DESC);

-- Server settings (key–value).
CREATE TABLE server_setting (
    key text NOT NULL,
    value text NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT server_setting_pkey PRIMARY KEY (key)
);

-- User accounts.
CREATE TABLE user_account (
    id bigint GENERATED ALWAYS AS IDENTITY,
    username text NOT NULL,
    display_name text NOT NULL,
    password_hash text NOT NULL,
    role text NOT NULL,
    disabled boolean DEFAULT false NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    last_login_at timestamp with time zone,
    pin_hash text,
    all_libraries boolean DEFAULT true NOT NULL,
    CONSTRAINT user_account_role_check CHECK (role IN ('admin', 'user')),
    CONSTRAINT user_account_username_check CHECK (((length(username) >= 1) AND (length(username) <= 64))),
    CONSTRAINT user_account_pkey PRIMARY KEY (id)
);
CREATE UNIQUE INDEX user_account_username_idx ON user_account (lower(username));

-- Libraries assigned to an account by the administrator.
CREATE TABLE user_library (
    user_id bigint NOT NULL,
    library_id bigint NOT NULL,
    CONSTRAINT user_library_pkey PRIMARY KEY (user_id, library_id),
    CONSTRAINT user_library_library_id_fkey FOREIGN KEY (library_id) REFERENCES library(id) ON DELETE CASCADE,
    CONSTRAINT user_library_user_id_fkey FOREIGN KEY (user_id) REFERENCES user_account(id) ON DELETE CASCADE
);

-- Profiles of an account; the main profile is the account itself.
CREATE TABLE user_profile (
    id bigint GENERATED ALWAYS AS IDENTITY,
    user_id bigint NOT NULL,
    name text NOT NULL,
    pin_hash text,
    all_libraries boolean DEFAULT true NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    child boolean DEFAULT false NOT NULL,
    CONSTRAINT user_profile_child_libraries CHECK (((NOT child) OR (NOT all_libraries))),
    CONSTRAINT user_profile_name_check CHECK (((length(name) >= 1) AND (length(name) <= 40))),
    CONSTRAINT user_profile_pkey PRIMARY KEY (id),
    CONSTRAINT user_profile_user_id_fkey FOREIGN KEY (user_id) REFERENCES user_account(id) ON DELETE CASCADE
);
CREATE UNIQUE INDEX user_profile_name_idx ON user_profile (user_id, lower(name));

-- Sign-in sessions of the web and of devices (only token hashes are stored).
CREATE TABLE user_session (
    token_hash text NOT NULL,
    user_id bigint NOT NULL,
    csrf_token text NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    last_seen_at timestamp with time zone DEFAULT now() NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    ip text,
    user_agent text,
    profile_id bigint,
    CONSTRAINT user_session_pkey PRIMARY KEY (token_hash),
    CONSTRAINT user_session_profile_id_fkey FOREIGN KEY (profile_id) REFERENCES user_profile(id) ON DELETE CASCADE,
    CONSTRAINT user_session_user_id_fkey FOREIGN KEY (user_id) REFERENCES user_account(id) ON DELETE CASCADE
);
CREATE INDEX user_session_expires_idx ON user_session (expires_at);
CREATE INDEX user_session_user_idx ON user_session (user_id);

-- Writing NFO files and images next to the media: a plan with a preview, applied with a backup, revertible.
CREATE TABLE write_plan (
    id bigint GENERATED ALWAYS AS IDENTITY,
    library_id bigint NOT NULL,
    status text NOT NULL,
    options jsonb DEFAULT '{}'::jsonb NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    applied_at timestamp with time zone,
    undone_at timestamp with time zone,
    auto boolean DEFAULT false NOT NULL,
    CONSTRAINT write_plan_status_check CHECK (status IN ('planned', 'applied', 'partial', 'undone', 'discarded')),
    CONSTRAINT write_plan_pkey PRIMARY KEY (id),
    CONSTRAINT write_plan_library_id_fkey FOREIGN KEY (library_id) REFERENCES library(id) ON DELETE CASCADE
);
CREATE INDEX write_plan_library_idx ON write_plan (library_id, created_at DESC);

-- Library check findings marked "ignore" by the administrator.
CREATE TABLE check_ignore (
    library_id bigint NOT NULL,
    code text NOT NULL,
    key text NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT check_ignore_pkey PRIMARY KEY (library_id, code, key),
    CONSTRAINT check_ignore_library_id_fkey FOREIGN KEY (library_id) REFERENCES library(id) ON DELETE CASCADE
);

-- Manual episode assignment of a deleted item, kept until it reappears.
CREATE TABLE detached_episode_mapping (
    item_id bigint NOT NULL,
    season integer NOT NULL,
    episode integer NOT NULL,
    episode_end integer,
    CONSTRAINT detached_episode_mapping_pkey PRIMARY KEY (item_id),
    CONSTRAINT detached_episode_mapping_item_id_fkey FOREIGN KEY (item_id) REFERENCES detached_item(item_id) ON DELETE CASCADE
);

-- Favourites of a deleted item, kept until it reappears.
CREATE TABLE detached_favorite (
    item_id bigint NOT NULL,
    user_id bigint NOT NULL,
    profile_id bigint,
    created_at timestamp with time zone NOT NULL,
    CONSTRAINT detached_favorite_item_id_fkey FOREIGN KEY (item_id) REFERENCES detached_item(item_id) ON DELETE CASCADE,
    CONSTRAINT detached_favorite_profile_id_fkey FOREIGN KEY (profile_id) REFERENCES user_profile(id) ON DELETE CASCADE,
    CONSTRAINT detached_favorite_user_id_fkey FOREIGN KEY (user_id) REFERENCES user_account(id) ON DELETE CASCADE
);
CREATE INDEX detached_favorite_idx ON detached_favorite (item_id);

-- Manual title identification of a deleted item, kept until it reappears.
CREATE TABLE detached_identification (
    item_id bigint NOT NULL,
    provider text NOT NULL,
    provider_id text NOT NULL,
    CONSTRAINT detached_identification_pkey PRIMARY KEY (item_id),
    CONSTRAINT detached_identification_item_id_fkey FOREIGN KEY (item_id) REFERENCES detached_item(item_id) ON DELETE CASCADE
);

-- Watch state of a deleted item, kept until it reappears.
CREATE TABLE detached_item_data (
    item_id bigint NOT NULL,
    user_id bigint NOT NULL,
    profile_id bigint,
    position_ms bigint NOT NULL,
    duration_ms bigint,
    played boolean NOT NULL,
    play_count integer NOT NULL,
    last_played_at timestamp with time zone NOT NULL,
    CONSTRAINT detached_item_data_item_id_fkey FOREIGN KEY (item_id) REFERENCES detached_item(item_id) ON DELETE CASCADE,
    CONSTRAINT detached_item_data_profile_id_fkey FOREIGN KEY (profile_id) REFERENCES user_profile(id) ON DELETE CASCADE,
    CONSTRAINT detached_item_data_user_id_fkey FOREIGN KEY (user_id) REFERENCES user_account(id) ON DELETE CASCADE
);
CREATE INDEX detached_item_data_idx ON detached_item_data (item_id);

-- Catalog items (movie, series, season, episode, video, track, book, photo …) found by the scanner.
CREATE TABLE item (
    id bigint GENERATED ALWAYS AS IDENTITY,
    library_id bigint NOT NULL,
    parent_id bigint,
    kind text NOT NULL,
    path text NOT NULL,
    title text NOT NULL,
    sort_title text NOT NULL,
    original_title text,
    year integer,
    plot text,
    season_number integer,
    episode_number integer,
    episode_end integer,
    identified boolean DEFAULT true NOT NULL,
    metadata_from text DEFAULT 'filename' NOT NULL,
    seen_scan bigint NOT NULL,
    added_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    announced boolean DEFAULT false NOT NULL,
    CONSTRAINT item_kind_check CHECK (kind IN ('movie', 'series', 'season', 'episode', 'video', 'audiobook', 'artist', 'album', 'track', 'book', 'photo')),
    CONSTRAINT item_pkey PRIMARY KEY (id),
    CONSTRAINT item_library_id_fkey FOREIGN KEY (library_id) REFERENCES library(id) ON DELETE CASCADE,
    CONSTRAINT item_parent_id_fkey FOREIGN KEY (parent_id) REFERENCES item(id) ON DELETE CASCADE
);
CREATE INDEX item_browse_idx ON item (library_id, sort_title COLLATE "cs-x-icu", id) WHERE (parent_id IS NULL);
CREATE INDEX item_children_idx ON item (parent_id, season_number, episode_number, id);
CREATE UNIQUE INDEX item_identity_idx ON item (library_id, kind, path);
CREATE INDEX item_parent_idx ON item (parent_id);
CREATE INDEX item_recent_idx ON item (library_id, added_at DESC, id DESC) WHERE (parent_id IS NULL);
CREATE INDEX item_unannounced_idx ON item (added_at) WHERE ((kind = 'episode'::text) AND (NOT announced));

-- Full cast and crew from providers.
CREATE TABLE item_credit (
    item_id bigint NOT NULL,
    person_id bigint NOT NULL,
    kind text NOT NULL,
    ord integer NOT NULL,
    "character" text,
    department text,
    job text,
    CONSTRAINT item_credit_kind_check CHECK (kind IN ('actor', 'guest', 'crew')),
    CONSTRAINT item_credit_pkey PRIMARY KEY (item_id, kind, ord),
    CONSTRAINT item_credit_item_id_fkey FOREIGN KEY (item_id) REFERENCES item(id) ON DELETE CASCADE,
    CONSTRAINT item_credit_person_id_fkey FOREIGN KEY (person_id) REFERENCES person(id) ON DELETE CASCADE
);
CREATE INDEX item_credit_person_idx ON item_credit (person_id);

-- Field values with their origin (nfo, tag, provider, user); a locked field is never overwritten by a scan.
CREATE TABLE item_field (
    item_id bigint NOT NULL,
    field text NOT NULL,
    value jsonb NOT NULL,
    source text NOT NULL,
    locked boolean DEFAULT false NOT NULL,
    CONSTRAINT item_field_source_check CHECK (source IN ('nfo', 'filename', 'tag', 'provider', 'user')),
    CONSTRAINT item_field_pkey PRIMARY KEY (item_id, field),
    CONSTRAINT item_field_item_id_fkey FOREIGN KEY (item_id) REFERENCES item(id) ON DELETE CASCADE
);
CREATE INDEX item_field_genre_idx ON item_field USING gin (value) WHERE (field = 'genres'::text);

-- Canonical genre keys of an item; label = the original text for unknown genres.
CREATE TABLE item_genre (
    item_id bigint NOT NULL,
    genre text NOT NULL,
    label text NOT NULL,
    CONSTRAINT item_genre_pkey PRIMARY KEY (item_id, genre),
    CONSTRAINT item_genre_item_id_fkey FOREIGN KEY (item_id) REFERENCES item(id) ON DELETE CASCADE
);
CREATE INDEX item_genre_idx ON item_genre (genre, item_id);

-- Local images of an item (next to the media).
CREATE TABLE item_image (
    item_id bigint NOT NULL,
    kind text NOT NULL,
    path text NOT NULL,
    CONSTRAINT item_image_pkey PRIMARY KEY (item_id, kind),
    CONSTRAINT item_image_item_id_fkey FOREIGN KEY (item_id) REFERENCES item(id) ON DELETE CASCADE
);

-- Inconsistencies found by the scanner (mojibake in an NFO, a different year …) for the health check.
CREATE TABLE item_issue (
    item_id bigint NOT NULL,
    code text NOT NULL,
    detail text,
    CONSTRAINT item_issue_pkey PRIMARY KEY (item_id, code),
    CONSTRAINT item_issue_item_id_fkey FOREIGN KEY (item_id) REFERENCES item(id) ON DELETE CASCADE
);

-- Manual metadata edits in the Media manager: the highest precedence; original values stay, so undo is immediate.
CREATE TABLE item_override (
    item_id bigint NOT NULL,
    field text NOT NULL,
    value jsonb NOT NULL,
    changed_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT item_override_pkey PRIMARY KEY (item_id, field),
    CONSTRAINT item_override_item_id_fkey FOREIGN KEY (item_id) REFERENCES item(id) ON DELETE CASCADE
);
CREATE INDEX item_override_genre_idx ON item_override USING gin (value) WHERE (field = 'genres'::text);

-- People of an item from local metadata (actors, directors, authors …).
CREATE TABLE item_person (
    item_id bigint NOT NULL,
    kind text NOT NULL,
    ord integer NOT NULL,
    name text NOT NULL,
    role text,
    image_path text,
    CONSTRAINT item_person_kind_check CHECK (kind IN ('actor', 'director', 'writer', 'author', 'narrator', 'artist')),
    CONSTRAINT item_person_pkey PRIMARY KEY (item_id, kind, ord),
    CONSTRAINT item_person_item_id_fkey FOREIGN KEY (item_id) REFERENCES item(id) ON DELETE CASCADE
);
CREATE INDEX item_person_name_idx ON item_person (lower(name));

-- Metadata from add-ons: one row per item (the first provider that found it); a scan does not delete it.
CREATE TABLE item_provider_metadata (
    item_id bigint NOT NULL,
    provider text NOT NULL,
    provider_id text,
    language text NOT NULL,
    override_nfo boolean DEFAULT false NOT NULL,
    stale boolean DEFAULT false NOT NULL,
    fields jsonb DEFAULT '{}'::jsonb NOT NULL,
    fetched_at timestamp with time zone DEFAULT now() NOT NULL,
    manual boolean DEFAULT false NOT NULL,
    CONSTRAINT item_provider_metadata_pkey PRIMARY KEY (item_id),
    CONSTRAINT item_provider_metadata_item_id_fkey FOREIGN KEY (item_id) REFERENCES item(id) ON DELETE CASCADE
);
CREATE INDEX item_provider_metadata_genre_idx ON item_provider_metadata USING gin (((fields -> 'genreKeys'::text)));
CREATE INDEX item_provider_metadata_provider_idx ON item_provider_metadata (provider);

-- Images from add-ons, stored in the cache; a rescan does not delete them. path NULL = nothing found (retried later).
CREATE TABLE item_remote_image (
    item_id bigint NOT NULL,
    kind text NOT NULL,
    provider text NOT NULL,
    path text,
    looked_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT item_remote_image_pkey PRIMARY KEY (item_id, kind),
    CONSTRAINT item_remote_image_item_id_fkey FOREIGN KEY (item_id) REFERENCES item(id) ON DELETE CASCADE
);

-- Media files of an item (versions, parts) with technical data from ffprobe.
CREATE TABLE media_file (
    id bigint GENERATED ALWAYS AS IDENTITY,
    item_id bigint NOT NULL,
    path text NOT NULL,
    size_bytes bigint NOT NULL,
    modified_at timestamp with time zone NOT NULL,
    version text,
    part integer DEFAULT 1 NOT NULL,
    media_info jsonb,
    probe_error text,
    probed_size bigint,
    probed_modified timestamp with time zone,
    CONSTRAINT media_file_path_key UNIQUE (path),
    CONSTRAINT media_file_pkey PRIMARY KEY (id),
    CONSTRAINT media_file_item_id_fkey FOREIGN KEY (item_id) REFERENCES item(id) ON DELETE CASCADE
);
CREATE INDEX media_file_item_idx ON media_file (item_id);
CREATE INDEX media_file_probe_idx ON media_file (id) WHERE ((probed_size IS NULL) OR (probed_size <> size_bytes) OR (probed_modified <> modified_at));

-- File segments for the player: intro and end credits.
CREATE TABLE media_segment (
    file_id bigint NOT NULL,
    kind text NOT NULL,
    start_ms bigint,
    end_ms bigint,
    manual boolean DEFAULT false NOT NULL,
    CONSTRAINT media_segment_check CHECK ((((start_ms IS NULL) = (end_ms IS NULL)) AND ((start_ms IS NULL) OR (start_ms < end_ms)))),
    CONSTRAINT media_segment_check1 CHECK ((manual OR (start_ms IS NOT NULL))),
    CONSTRAINT media_segment_kind_check CHECK (kind IN ('intro', 'credits')),
    CONSTRAINT media_segment_pkey PRIMARY KEY (file_id, kind),
    CONSTRAINT media_segment_file_id_fkey FOREIGN KEY (file_id) REFERENCES media_file(id) ON DELETE CASCADE
);

-- What has already been compared for segment detection (file size and number of episodes).
CREATE TABLE media_segment_scan (
    file_id bigint NOT NULL,
    size_bytes bigint NOT NULL,
    compared integer NOT NULL,
    scanned_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT media_segment_scan_pkey PRIMARY KEY (file_id),
    CONSTRAINT media_segment_scan_file_id_fkey FOREIGN KEY (file_id) REFERENCES media_file(id) ON DELETE CASCADE
);

-- User notifications (new episode of a watched series, administrator notices).
CREATE TABLE notification (
    id bigint GENERATED ALWAYS AS IDENTITY,
    user_id bigint NOT NULL,
    profile_id bigint,
    kind text NOT NULL,
    subject text NOT NULL,
    detail text,
    amount integer DEFAULT 1 NOT NULL,
    item_id bigint,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    read_at timestamp with time zone,
    CONSTRAINT notification_pkey PRIMARY KEY (id),
    CONSTRAINT notification_item_id_fkey FOREIGN KEY (item_id) REFERENCES item(id) ON DELETE CASCADE,
    CONSTRAINT notification_profile_id_fkey FOREIGN KEY (profile_id) REFERENCES user_profile(id) ON DELETE CASCADE,
    CONSTRAINT notification_user_id_fkey FOREIGN KEY (user_id) REFERENCES user_account(id) ON DELETE CASCADE
);
CREATE INDEX notification_created_idx ON notification (created_at);
CREATE INDEX notification_item_idx ON notification (item_id);
CREATE INDEX notification_user_idx ON notification (user_id, created_at DESC);

-- Notification kinds a user turned off; a missing row = on.
CREATE TABLE notification_muted (
    user_id bigint NOT NULL,
    kind text NOT NULL,
    CONSTRAINT notification_muted_pkey PRIMARY KEY (user_id, kind),
    CONSTRAINT notification_muted_user_id_fkey FOREIGN KEY (user_id) REFERENCES user_account(id) ON DELETE CASCADE
);

-- Playback history (activity, statistics).
CREATE TABLE playback_history (
    id bigint GENERATED ALWAYS AS IDENTITY,
    user_id bigint NOT NULL,
    profile_id bigint,
    item_id bigint,
    title text NOT NULL,
    device text,
    ip text,
    method text DEFAULT 'direct' NOT NULL,
    hardware boolean DEFAULT false NOT NULL,
    source_codec text,
    source_width integer,
    source_hdr text,
    started_at timestamp with time zone DEFAULT now() NOT NULL,
    last_seen_at timestamp with time zone DEFAULT now() NOT NULL,
    start_position_ms bigint DEFAULT 0 NOT NULL,
    position_ms bigint DEFAULT 0 NOT NULL,
    duration_ms bigint,
    watched_ms bigint DEFAULT 0 NOT NULL,
    startup_ms integer,
    stalls integer DEFAULT 0 NOT NULL,
    stall_ms bigint DEFAULT 0 NOT NULL,
    dropped_frames integer DEFAULT 0 NOT NULL,
    bandwidth_kbps integer,
    error text,
    detached_item_id bigint,
    CONSTRAINT playback_history_method_check CHECK (method IN ('direct', 'remux', 'transcode')),
    CONSTRAINT playback_history_pkey PRIMARY KEY (id),
    CONSTRAINT playback_history_detached_item_id_fkey FOREIGN KEY (detached_item_id) REFERENCES detached_item(item_id) ON DELETE SET NULL,
    CONSTRAINT playback_history_item_id_fkey FOREIGN KEY (item_id) REFERENCES item(id) ON DELETE SET NULL,
    CONSTRAINT playback_history_profile_id_fkey FOREIGN KEY (profile_id) REFERENCES user_profile(id) ON DELETE CASCADE,
    CONSTRAINT playback_history_user_id_fkey FOREIGN KEY (user_id) REFERENCES user_account(id) ON DELETE CASCADE
);
CREATE INDEX playback_history_detached_idx ON playback_history (detached_item_id) WHERE (detached_item_id IS NOT NULL);
CREATE INDEX playback_history_item_idx ON playback_history (item_id) WHERE (item_id IS NOT NULL);
CREATE INDEX playback_history_recent_idx ON playback_history (started_at DESC);
CREATE INDEX playback_history_user_idx ON playback_history (user_id, started_at);

-- Audio and subtitle language preferences per profile.
CREATE TABLE playback_preference (
    user_id bigint NOT NULL,
    profile_id bigint,
    audio_language text,
    subtitle_language text,
    subtitle_mode text DEFAULT 'auto' NOT NULL,
    CONSTRAINT playback_preference_audio_language_check CHECK ((audio_language ~ '^[a-z]{2,3}$')),
    CONSTRAINT playback_preference_subtitle_language_check CHECK ((subtitle_language ~ '^[a-z]{2,3}$')),
    CONSTRAINT playback_preference_subtitle_mode_check CHECK (subtitle_mode IN ('off', 'auto', 'always', 'forced')),
    CONSTRAINT playback_preference_profile_id_fkey FOREIGN KEY (profile_id) REFERENCES user_profile(id) ON DELETE CASCADE,
    CONSTRAINT playback_preference_user_id_fkey FOREIGN KEY (user_id) REFERENCES user_account(id) ON DELETE CASCADE
);
CREATE UNIQUE INDEX playback_preference_owner ON playback_preference (user_id, COALESCE(profile_id, (0)::bigint));

-- Playlists of an account / profile.
CREATE TABLE playlist (
    id bigint GENERATED ALWAYS AS IDENTITY,
    user_id bigint NOT NULL,
    profile_id bigint,
    name text NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT playlist_pkey PRIMARY KEY (id),
    CONSTRAINT playlist_profile_id_fkey FOREIGN KEY (profile_id) REFERENCES user_profile(id) ON DELETE CASCADE,
    CONSTRAINT playlist_user_id_fkey FOREIGN KEY (user_id) REFERENCES user_account(id) ON DELETE CASCADE
);
CREATE INDEX playlist_owner_idx ON playlist (user_id, COALESCE(profile_id, (0)::bigint));

-- Items of a playlist in order.
CREATE TABLE playlist_item (
    playlist_id bigint NOT NULL,
    "position" integer NOT NULL,
    item_id bigint NOT NULL,
    added_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT playlist_item_pkey PRIMARY KEY (playlist_id, "position"),
    CONSTRAINT playlist_item_item_id_fkey FOREIGN KEY (item_id) REFERENCES item(id) ON DELETE CASCADE,
    CONSTRAINT playlist_item_playlist_id_fkey FOREIGN KEY (playlist_id) REFERENCES playlist(id) ON DELETE CASCADE
);
CREATE INDEX playlist_item_item_idx ON playlist_item (item_id);

-- Libraries visible to a profile (a subset of the account's libraries).
CREATE TABLE profile_library (
    profile_id bigint NOT NULL,
    library_id bigint NOT NULL,
    CONSTRAINT profile_library_pkey PRIMARY KEY (profile_id, library_id),
    CONSTRAINT profile_library_library_id_fkey FOREIGN KEY (library_id) REFERENCES library(id) ON DELETE CASCADE,
    CONSTRAINT profile_library_profile_id_fkey FOREIGN KEY (profile_id) REFERENCES user_profile(id) ON DELETE CASCADE
);

-- One rename/move operation of a plan.
CREATE TABLE rename_op (
    plan_id bigint NOT NULL,
    n integer NOT NULL,
    item_id bigint,
    title text NOT NULL,
    kind text NOT NULL,
    source text NOT NULL,
    target text NOT NULL,
    reason text,
    size_bytes bigint,
    modified_at timestamp with time zone,
    status text DEFAULT 'planned' NOT NULL,
    message text,
    created_dirs text[],
    CONSTRAINT rename_op_kind_check CHECK (kind IN ('file', 'folder')),
    CONSTRAINT rename_op_status_check CHECK (status IN ('planned', 'blocked', 'done', 'skipped', 'failed', 'undone', 'rejected', 'stale')),
    CONSTRAINT rename_op_pkey PRIMARY KEY (plan_id, n),
    CONSTRAINT rename_op_plan_id_fkey FOREIGN KEY (plan_id) REFERENCES rename_plan(id) ON DELETE CASCADE
);

-- Rejected rename proposals; the same proposal is not offered again.
CREATE TABLE rename_rejection (
    item_id bigint NOT NULL,
    fingerprint text NOT NULL,
    rejected_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT rename_rejection_pkey PRIMARY KEY (item_id),
    CONSTRAINT rename_rejection_item_id_fkey FOREIGN KEY (item_id) REFERENCES item(id) ON DELETE CASCADE
);

-- Smart collections: saved filters per account and profile, optionally pinned to the home page.
CREATE TABLE smart_collection (
    id bigint GENERATED ALWAYS AS IDENTITY,
    user_id bigint NOT NULL,
    profile_id bigint,
    name text NOT NULL,
    filter jsonb NOT NULL,
    pinned boolean DEFAULT false NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT smart_collection_name_check CHECK (((length(name) >= 1) AND (length(name) <= 100))),
    CONSTRAINT smart_collection_pkey PRIMARY KEY (id),
    CONSTRAINT smart_collection_profile_id_fkey FOREIGN KEY (profile_id) REFERENCES user_profile(id) ON DELETE CASCADE,
    CONSTRAINT smart_collection_user_id_fkey FOREIGN KEY (user_id) REFERENCES user_account(id) ON DELETE CASCADE
);
CREATE INDEX smart_collection_owner_idx ON smart_collection (user_id, COALESCE(profile_id, (0)::bigint));

-- Subtitles downloaded by an add-on; only files the server created itself can be removed.
CREATE TABLE subtitle_download (
    id bigint GENERATED ALWAYS AS IDENTITY,
    file_id bigint,
    library_id bigint NOT NULL,
    path text NOT NULL,
    language text NOT NULL,
    provider text NOT NULL,
    provider_ref text NOT NULL,
    size_bytes bigint NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT subtitle_download_path_key UNIQUE (path),
    CONSTRAINT subtitle_download_pkey PRIMARY KEY (id),
    CONSTRAINT subtitle_download_file_id_fkey FOREIGN KEY (file_id) REFERENCES media_file(id) ON DELETE SET NULL,
    CONSTRAINT subtitle_download_library_id_fkey FOREIGN KEY (library_id) REFERENCES library(id) ON DELETE CASCADE
);
CREATE INDEX subtitle_download_file_idx ON subtitle_download (file_id);

-- Subtitle files next to a video (external and downloaded).
CREATE TABLE subtitle_file (
    item_id bigint NOT NULL,
    path text NOT NULL,
    language text,
    forced boolean DEFAULT false NOT NULL,
    sdh boolean DEFAULT false NOT NULL,
    format text NOT NULL,
    id bigint GENERATED ALWAYS AS IDENTITY,
    CONSTRAINT subtitle_file_id_key UNIQUE (id),
    CONSTRAINT subtitle_file_path_key UNIQUE (path),
    CONSTRAINT subtitle_file_item_id_fkey FOREIGN KEY (item_id) REFERENCES item(id) ON DELETE CASCADE
);
CREATE INDEX subtitle_file_item_idx ON subtitle_file (item_id);

-- Lyrics from add-ons (local .lrc/.txt and tags are always read directly).
CREATE TABLE track_lyrics (
    file_id bigint NOT NULL,
    source text,
    synced boolean DEFAULT false NOT NULL,
    content text,
    url text,
    fetched_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT track_lyrics_pkey PRIMARY KEY (file_id),
    CONSTRAINT track_lyrics_file_id_fkey FOREIGN KEY (file_id) REFERENCES media_file(id) ON DELETE CASCADE
);

-- Watch state of a profile: position, watched, play count, last played.
CREATE TABLE user_item_data (
    id bigint GENERATED ALWAYS AS IDENTITY,
    user_id bigint NOT NULL,
    profile_id bigint,
    item_id bigint NOT NULL,
    position_ms bigint DEFAULT 0 NOT NULL,
    duration_ms bigint,
    played boolean DEFAULT false NOT NULL,
    play_count integer DEFAULT 0 NOT NULL,
    last_played_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT user_item_data_pkey PRIMARY KEY (id),
    CONSTRAINT user_item_data_item_id_fkey FOREIGN KEY (item_id) REFERENCES item(id) ON DELETE CASCADE,
    CONSTRAINT user_item_data_profile_id_fkey FOREIGN KEY (profile_id) REFERENCES user_profile(id) ON DELETE CASCADE,
    CONSTRAINT user_item_data_user_id_fkey FOREIGN KEY (user_id) REFERENCES user_account(id) ON DELETE CASCADE
);
CREATE INDEX user_item_data_continue_idx ON user_item_data (user_id, COALESCE(profile_id, (0)::bigint), last_played_at DESC) WHERE ((position_ms > 0) AND (NOT played));
CREATE INDEX user_item_data_item_idx ON user_item_data (item_id);
CREATE UNIQUE INDEX user_item_data_key_idx ON user_item_data (user_id, COALESCE(profile_id, (0)::bigint), item_id);

-- One write operation = one file; before_sha guards against files changed since planning.
CREATE TABLE write_op (
    plan_id bigint NOT NULL,
    n integer NOT NULL,
    item_id bigint,
    title text NOT NULL,
    kind text NOT NULL,
    action text NOT NULL,
    path text NOT NULL,
    changes text,
    content text,
    source text,
    before_sha text,
    after_sha text,
    backup text,
    status text DEFAULT 'planned' NOT NULL,
    message text,
    CONSTRAINT write_op_action_check CHECK (action IN ('create', 'update')),
    CONSTRAINT write_op_kind_check CHECK (kind IN ('nfo', 'image')),
    CONSTRAINT write_op_status_check CHECK (status IN ('planned', 'done', 'skipped', 'failed', 'undone', 'rejected', 'stale')),
    CONSTRAINT write_op_pkey PRIMARY KEY (plan_id, n),
    CONSTRAINT write_op_item_id_fkey FOREIGN KEY (item_id) REFERENCES item(id) ON DELETE SET NULL,
    CONSTRAINT write_op_plan_id_fkey FOREIGN KEY (plan_id) REFERENCES write_plan(id) ON DELETE CASCADE
);
CREATE INDEX write_op_item_idx ON write_op (item_id) WHERE (item_id IS NOT NULL);

-- Rejected parts of a write proposal (nfo, poster, fanart, logo); the same part is not offered again.
CREATE TABLE write_rejection (
    item_id bigint NOT NULL,
    part text NOT NULL,
    fingerprint text NOT NULL,
    rejected_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT write_rejection_pkey PRIMARY KEY (item_id, part),
    CONSTRAINT write_rejection_item_id_fkey FOREIGN KEY (item_id) REFERENCES item(id) ON DELETE CASCADE
);

-- Manual episode assignment (season and episode at the provider, also ranges and specials); survives scans.
CREATE TABLE episode_mapping (
    item_id bigint NOT NULL,
    season integer NOT NULL,
    episode integer NOT NULL,
    episode_end integer,
    CONSTRAINT episode_mapping_check CHECK (((episode_end IS NULL) OR (episode_end >= episode))),
    CONSTRAINT episode_mapping_episode_check CHECK ((episode >= 0)),
    CONSTRAINT episode_mapping_season_check CHECK ((season >= 0)),
    CONSTRAINT episode_mapping_pkey PRIMARY KEY (item_id),
    CONSTRAINT episode_mapping_item_id_fkey FOREIGN KEY (item_id) REFERENCES item(id) ON DELETE CASCADE
);

-- External IDs of an item (tmdb, imdb, tvdb, musicbrainz …).
CREATE TABLE external_id (
    item_id bigint NOT NULL,
    provider text NOT NULL,
    value text NOT NULL,
    CONSTRAINT external_id_pkey PRIMARY KEY (item_id, provider),
    CONSTRAINT external_id_item_id_fkey FOREIGN KEY (item_id) REFERENCES item(id) ON DELETE CASCADE
);
CREATE INDEX external_id_lookup_idx ON external_id (provider, value);

-- My list: favourite library items and live TV stations.
CREATE TABLE favorite (
    id bigint GENERATED ALWAYS AS IDENTITY,
    user_id bigint NOT NULL,
    profile_id bigint,
    item_id bigint,
    station_id bigint,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT favorite_check CHECK (((item_id IS NULL) <> (station_id IS NULL))),
    CONSTRAINT favorite_pkey PRIMARY KEY (id),
    CONSTRAINT favorite_item_id_fkey FOREIGN KEY (item_id) REFERENCES item(id) ON DELETE CASCADE,
    CONSTRAINT favorite_profile_id_fkey FOREIGN KEY (profile_id) REFERENCES user_profile(id) ON DELETE CASCADE,
    CONSTRAINT favorite_user_id_fkey FOREIGN KEY (user_id) REFERENCES user_account(id) ON DELETE CASCADE
);
CREATE INDEX favorite_item_fk_idx ON favorite (item_id) WHERE (item_id IS NOT NULL);
CREATE UNIQUE INDEX favorite_item_idx ON favorite (user_id, COALESCE(profile_id, (0)::bigint), item_id) WHERE (item_id IS NOT NULL);
CREATE UNIQUE INDEX favorite_station_idx ON favorite (user_id, COALESCE(profile_id, (0)::bigint), station_id) WHERE (station_id IS NOT NULL);

-- Live TV channels as supplied by add-ons (sources of a station).
CREATE TABLE live_channel (
    id bigint GENERATED ALWAYS AS IDENTITY,
    addon_id text NOT NULL,
    channel_id text NOT NULL,
    category_id text,
    name text NOT NULL,
    number integer,
    logo text,
    epg_id text,
    custom_name text,
    custom_number integer,
    hidden boolean DEFAULT false NOT NULL,
    missing boolean DEFAULT false NOT NULL,
    seen_at timestamp with time zone DEFAULT now() NOT NULL,
    station_id bigint,
    priority integer,
    pinned boolean DEFAULT false NOT NULL,
    check_status text,
    check_codec text,
    check_width integer,
    check_height integer,
    checked_at timestamp with time zone,
    audio_language text,
    verdict text,
    real_name text,
    note text,
    reviewed_at timestamp with time zone,
    CONSTRAINT live_channel_check_status_check CHECK (check_status IN ('ok', 'stall', 'dead')),
    CONSTRAINT live_channel_verdict_check CHECK (verdict IN ('ok', 'unsure', 'wrong')),
    CONSTRAINT live_channel_addon_id_channel_id_key UNIQUE (addon_id, channel_id),
    CONSTRAINT live_channel_pkey PRIMARY KEY (id)
);
CREATE INDEX live_channel_category_idx ON live_channel (addon_id, category_id);
CREATE INDEX live_channel_station_idx ON live_channel (station_id);

-- Live TV stations (merged channels of all sources).
CREATE TABLE live_station (
    id bigint GENERATED ALWAYS AS IDENTITY,
    origin_addon text NOT NULL,
    merge_key text,
    name text NOT NULL,
    custom_name text,
    custom_number integer,
    hidden boolean DEFAULT false NOT NULL,
    merge_dismissed boolean DEFAULT false NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    guide_mode text DEFAULT 'auto' NOT NULL,
    guide_id text,
    logo_channel bigint,
    custom_logo bytea,
    custom_logo_type text,
    CONSTRAINT live_station_guide_mode_check CHECK (guide_mode IN ('auto', 'manual', 'none')),
    CONSTRAINT live_station_pkey PRIMARY KEY (id),
    CONSTRAINT live_station_logo_channel_fkey FOREIGN KEY (logo_channel) REFERENCES live_channel(id) ON DELETE SET NULL
);
CREATE UNIQUE INDEX live_station_key_idx ON live_station (origin_addon, merge_key) WHERE (merge_key IS NOT NULL);

-- Live TV watching for statistics and Year in review: one viewing of a station = one row.
CREATE TABLE live_watch_history (
    id bigint GENERATED ALWAYS AS IDENTITY,
    user_id bigint NOT NULL,
    profile_id bigint,
    station_id bigint,
    station_name text NOT NULL,
    started_at timestamp with time zone DEFAULT now() NOT NULL,
    last_seen_at timestamp with time zone DEFAULT now() NOT NULL,
    watched_ms bigint DEFAULT 0 NOT NULL,
    CONSTRAINT live_watch_history_pkey PRIMARY KEY (id),
    CONSTRAINT live_watch_history_profile_id_fkey FOREIGN KEY (profile_id) REFERENCES user_profile(id) ON DELETE CASCADE,
    CONSTRAINT live_watch_history_station_id_fkey FOREIGN KEY (station_id) REFERENCES live_station(id) ON DELETE SET NULL,
    CONSTRAINT live_watch_history_user_id_fkey FOREIGN KEY (user_id) REFERENCES user_account(id) ON DELETE CASCADE
);
CREATE INDEX live_watch_history_user_idx ON live_watch_history (user_id, started_at);

-- Queue of manual live TV source checks; survives a server restart.
CREATE TABLE live_check_queue (
    station_id bigint NOT NULL,
    queued_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT live_check_queue_pkey PRIMARY KEY (station_id),
    CONSTRAINT live_check_queue_station_id_fkey FOREIGN KEY (station_id) REFERENCES live_station(id) ON DELETE CASCADE
);

-- A station can be in several custom categories.
CREATE TABLE live_group_station (
    group_id bigint NOT NULL,
    station_id bigint NOT NULL,
    CONSTRAINT live_group_station_pkey PRIMARY KEY (group_id, station_id),
    CONSTRAINT live_group_station_group_id_fkey FOREIGN KEY (group_id) REFERENCES live_group(id) ON DELETE CASCADE,
    CONSTRAINT live_group_station_station_id_fkey FOREIGN KEY (station_id) REFERENCES live_station(id) ON DELETE CASCADE
);
CREATE INDEX live_group_station_station ON live_group_station (station_id);

-- Recording rules (all episodes of a programme on a station).
CREATE TABLE live_recording_rule (
    id bigint GENERATED ALWAYS AS IDENTITY,
    user_id bigint NOT NULL,
    station_id bigint NOT NULL,
    title text NOT NULL,
    keep integer,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT live_recording_rule_keep_check CHECK ((keep > 0)),
    CONSTRAINT live_recording_rule_pkey PRIMARY KEY (id),
    CONSTRAINT live_recording_rule_station_id_title_key UNIQUE (station_id, title),
    CONSTRAINT live_recording_rule_station_id_fkey FOREIGN KEY (station_id) REFERENCES live_station(id) ON DELETE CASCADE,
    CONSTRAINT live_recording_rule_user_id_fkey FOREIGN KEY (user_id) REFERENCES user_account(id) ON DELETE CASCADE
);

-- Programme reminders of a user / profile.
CREATE TABLE live_reminder (
    id bigint GENERATED ALWAYS AS IDENTITY,
    user_id bigint NOT NULL,
    profile_id bigint,
    station_id bigint NOT NULL,
    start_at timestamp with time zone NOT NULL,
    stop_at timestamp with time zone NOT NULL,
    title text NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT live_reminder_pkey PRIMARY KEY (id),
    CONSTRAINT live_reminder_profile_id_fkey FOREIGN KEY (profile_id) REFERENCES user_profile(id) ON DELETE CASCADE,
    CONSTRAINT live_reminder_station_id_fkey FOREIGN KEY (station_id) REFERENCES live_station(id) ON DELETE CASCADE,
    CONSTRAINT live_reminder_user_id_fkey FOREIGN KEY (user_id) REFERENCES user_account(id) ON DELETE CASCADE
);
CREATE UNIQUE INDEX live_reminder_idx ON live_reminder (user_id, COALESCE(profile_id, (0)::bigint), station_id, start_at);

-- Individual live TV recordings.
CREATE TABLE live_recording (
    id bigint GENERATED ALWAYS AS IDENTITY,
    user_id bigint,
    rule_id bigint,
    station_id bigint,
    station_name text NOT NULL,
    title text NOT NULL,
    subtitle text,
    episode text,
    description text,
    category text,
    start_at timestamp with time zone NOT NULL,
    stop_at timestamp with time zone NOT NULL,
    status text DEFAULT 'scheduled' NOT NULL,
    error text,
    path text,
    size_bytes bigint,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    finished_at timestamp with time zone,
    CONSTRAINT live_recording_status_check CHECK (status IN ('scheduled', 'recording', 'done', 'incomplete', 'failed', 'cancelled')),
    CONSTRAINT live_recording_pkey PRIMARY KEY (id),
    CONSTRAINT live_recording_rule_id_fkey FOREIGN KEY (rule_id) REFERENCES live_recording_rule(id) ON DELETE SET NULL,
    CONSTRAINT live_recording_station_id_fkey FOREIGN KEY (station_id) REFERENCES live_station(id) ON DELETE SET NULL,
    CONSTRAINT live_recording_user_id_fkey FOREIGN KEY (user_id) REFERENCES user_account(id) ON DELETE SET NULL
);
CREATE UNIQUE INDEX live_recording_programme_idx ON live_recording (station_id, start_at);
CREATE INDEX live_recording_rule_idx ON live_recording (rule_id);
CREATE INDEX live_recording_status_idx ON live_recording (status, start_at);

ALTER TABLE favorite ADD CONSTRAINT favorite_station_id_fkey FOREIGN KEY (station_id) REFERENCES live_station(id) ON DELETE CASCADE;
ALTER TABLE live_channel ADD CONSTRAINT live_channel_station_id_fkey FOREIGN KEY (station_id) REFERENCES live_station(id) ON DELETE SET NULL;
