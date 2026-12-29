-- Webhooks: server events (playback, new library items, finished recordings) sent to Home Assistant, n8n and
-- other systems. Each target has its own secret for signing the requests (HMAC-SHA256) and a list of events.
CREATE TABLE webhook (
    id bigint GENERATED ALWAYS AS IDENTITY,
    name text NOT NULL,
    url text NOT NULL,
    secret text NOT NULL,
    events text[] DEFAULT '{}' NOT NULL,
    enabled boolean DEFAULT true NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    -- the last delivery: time, HTTP status (null = no answer) and error
    last_at timestamp with time zone,
    last_status integer,
    last_error text,
    CONSTRAINT webhook_pkey PRIMARY KEY (id),
    CONSTRAINT webhook_name_check CHECK (length(name) BETWEEN 1 AND 80),
    CONSTRAINT webhook_url_check CHECK (url ~ '^https?://')
);
