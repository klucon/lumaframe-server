-- Metadata lock: a locked field keeps its value; scans and add-ons cannot change it until it is unlocked.
-- Locking a field without a manual edit pins its current value (pinned = the row exists only because of the lock,
-- unlocking removes it); locking a manual edit keeps the edit, unlocking only clears the flag.
ALTER TABLE item_override
    ADD COLUMN locked boolean NOT NULL DEFAULT false,
    ADD COLUMN pinned boolean NOT NULL DEFAULT false;
