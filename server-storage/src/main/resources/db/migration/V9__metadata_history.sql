-- History of metadata changes of titles: who, when and what changed (manual edit, add-on, scan), with the
-- previous value so it can be restored. Only real changes of existing values are recorded (not the first scan or
-- the first add-on download, which would flood the history), for the fields editable in the Media manager.
-- Scans update field values in place (only changed values are written), so a rescan records only real changes.
CREATE TABLE item_metadata_change (
    id bigint GENERATED ALWAYS AS IDENTITY,
    item_id bigint NOT NULL,
    field text NOT NULL,
    old_value jsonb,
    new_value jsonb,
    -- user | lock | nfo | filename | tag | provider:<id>
    source text NOT NULL,
    actor_id bigint,
    changed_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT item_metadata_change_pkey PRIMARY KEY (id),
    CONSTRAINT item_metadata_change_item_id_fkey FOREIGN KEY (item_id) REFERENCES item(id) ON DELETE CASCADE,
    CONSTRAINT item_metadata_change_actor_id_fkey FOREIGN KEY (actor_id) REFERENCES user_account(id) ON DELETE SET NULL
);
CREATE INDEX item_metadata_change_item_idx ON item_metadata_change (item_id, changed_at DESC, id DESC);
CREATE INDEX item_metadata_change_time_idx ON item_metadata_change (changed_at);

CREATE FUNCTION lumaframe_metadata_field(name text) RETURNS boolean LANGUAGE sql IMMUTABLE AS $$
    SELECT name IN ('title', 'originalTitle', 'year', 'plot', 'tagline', 'genres', 'rating', 'certification', 'runtime',
                    'premiered', 'studios', 'countries', 'collection')
$$;

-- The account making a manual change: set by the server for the transaction (lumaframe.actor), otherwise NULL.
CREATE FUNCTION lumaframe_metadata_actor() RETURNS bigint LANGUAGE sql STABLE AS $$
    SELECT NULLIF(current_setting('lumaframe.actor', true), '')::bigint
$$;

CREATE FUNCTION lumaframe_log_item_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.title IS DISTINCT FROM OLD.title THEN
        INSERT INTO item_metadata_change (item_id, field, old_value, new_value, source)
        VALUES (NEW.id, 'title', to_jsonb(OLD.title), to_jsonb(NEW.title), NEW.metadata_from);
    END IF;
    IF NEW.original_title IS DISTINCT FROM OLD.original_title THEN
        INSERT INTO item_metadata_change (item_id, field, old_value, new_value, source)
        VALUES (NEW.id, 'originalTitle', to_jsonb(OLD.original_title), to_jsonb(NEW.original_title), NEW.metadata_from);
    END IF;
    IF NEW.year IS DISTINCT FROM OLD.year THEN
        INSERT INTO item_metadata_change (item_id, field, old_value, new_value, source)
        VALUES (NEW.id, 'year', to_jsonb(OLD.year), to_jsonb(NEW.year), NEW.metadata_from);
    END IF;
    IF NEW.plot IS DISTINCT FROM OLD.plot THEN
        INSERT INTO item_metadata_change (item_id, field, old_value, new_value, source)
        VALUES (NEW.id, 'plot', to_jsonb(OLD.plot), to_jsonb(NEW.plot), NEW.metadata_from);
    END IF;
    RETURN NULL;
END
$$;
CREATE TRIGGER item_metadata_history AFTER UPDATE OF title, original_title, year, plot ON item
    FOR EACH ROW EXECUTE FUNCTION lumaframe_log_item_change();

CREATE FUNCTION lumaframe_log_field_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF lumaframe_metadata_field(NEW.field) AND NEW.value IS DISTINCT FROM OLD.value THEN
            INSERT INTO item_metadata_change (item_id, field, old_value, new_value, source)
            VALUES (NEW.item_id, NEW.field, OLD.value, NEW.value, NEW.source);
        END IF;
    -- Deleting the item itself removes its fields too (cascade): that is not a change of a field.
    ELSIF lumaframe_metadata_field(OLD.field) AND EXISTS (SELECT 1 FROM item WHERE id = OLD.item_id) THEN
        INSERT INTO item_metadata_change (item_id, field, old_value, new_value, source)
        VALUES (OLD.item_id, OLD.field, OLD.value, NULL, OLD.source);
    END IF;
    RETURN NULL;
END
$$;
CREATE TRIGGER item_field_history AFTER UPDATE OR DELETE ON item_field
    FOR EACH ROW EXECUTE FUNCTION lumaframe_log_field_change();

CREATE FUNCTION lumaframe_log_provider_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO item_metadata_change (item_id, field, old_value, new_value, source)
    SELECT NEW.item_id, k, OLD.fields -> k, NEW.fields -> k, 'provider:' || NEW.provider
    FROM (SELECT jsonb_object_keys(OLD.fields) UNION SELECT jsonb_object_keys(NEW.fields)) AS keys(k)
    WHERE lumaframe_metadata_field(k) AND (OLD.fields -> k) IS DISTINCT FROM (NEW.fields -> k);
    RETURN NULL;
END
$$;
CREATE TRIGGER item_provider_history AFTER UPDATE OF fields ON item_provider_metadata
    FOR EACH ROW EXECUTE FUNCTION lumaframe_log_provider_change();

CREATE FUNCTION lumaframe_log_override_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF lumaframe_metadata_field(NEW.field) THEN
            INSERT INTO item_metadata_change (item_id, field, old_value, new_value, source, actor_id)
            VALUES (NEW.item_id, NEW.field, NULL, NEW.value, CASE WHEN NEW.pinned THEN 'lock' ELSE 'user' END, lumaframe_metadata_actor());
        END IF;
    ELSIF TG_OP = 'UPDATE' THEN
        IF lumaframe_metadata_field(NEW.field) AND NEW.value IS DISTINCT FROM OLD.value THEN
            INSERT INTO item_metadata_change (item_id, field, old_value, new_value, source, actor_id)
            VALUES (NEW.item_id, NEW.field, OLD.value, NEW.value, 'user', lumaframe_metadata_actor());
        END IF;
    ELSIF lumaframe_metadata_field(OLD.field) AND EXISTS (SELECT 1 FROM item WHERE id = OLD.item_id) THEN
        INSERT INTO item_metadata_change (item_id, field, old_value, new_value, source, actor_id)
        VALUES (OLD.item_id, OLD.field, OLD.value, NULL, CASE WHEN OLD.pinned THEN 'lock' ELSE 'user' END, lumaframe_metadata_actor());
    END IF;
    RETURN NULL;
END
$$;
CREATE TRIGGER item_override_history AFTER INSERT OR UPDATE OR DELETE ON item_override
    FOR EACH ROW EXECUTE FUNCTION lumaframe_log_override_change();
