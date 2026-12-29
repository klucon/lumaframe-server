-- My TV evening: a reminder that switches to the channel by itself at the start (the viewer can stay).
ALTER TABLE live_reminder ADD COLUMN auto_switch boolean DEFAULT false NOT NULL;
