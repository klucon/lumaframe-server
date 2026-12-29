-- Display mode: boards for a TV or a browser on the wall at home, in an office or a club room. A board is
-- a list of slides (announcement, photos, memories, clock, video) as JSON checked by the API; the client plays them round.
CREATE TABLE display_board (
    id bigint GENERATED ALWAYS AS IDENTITY,
    name text NOT NULL,
    slides jsonb DEFAULT '[]' NOT NULL,
    seconds integer DEFAULT 15 NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT display_board_pkey PRIMARY KEY (id),
    CONSTRAINT display_board_name_check CHECK (length(name) BETWEEN 1 AND 80),
    CONSTRAINT display_board_seconds_check CHECK (seconds BETWEEN 5 AND 3600),
    CONSTRAINT display_board_slides_check CHECK (jsonb_typeof(slides) = 'array')
);
