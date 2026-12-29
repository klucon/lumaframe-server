-- Deleting recordings by age: days after the recording finished and days after the owner watched it.
-- NULL = the administrator's default applies, 0 = never by this rule.
ALTER TABLE live_recording_rule
    ADD COLUMN max_age_days integer CHECK (max_age_days >= 0),
    ADD COLUMN watched_age_days integer CHECK (watched_age_days >= 0);
CREATE INDEX live_recording_finished_idx ON live_recording (finished_at) WHERE status IN ('done', 'incomplete');
