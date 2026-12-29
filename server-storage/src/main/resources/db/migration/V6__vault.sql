-- Vault: a library hidden behind a PIN until a session unlocks it.
ALTER TABLE library ADD COLUMN vault boolean DEFAULT false NOT NULL;
CREATE TABLE vault_pin (
    id smallint DEFAULT 1 NOT NULL,
    pin_hash text NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT vault_pin_pkey PRIMARY KEY (id),
    CONSTRAINT vault_pin_single CHECK (id = 1)
);
