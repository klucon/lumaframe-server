-- Device manager with playback capabilities: what the device declares when it asks for playback
-- and the results of real playback tests run by the client; both belong to the sign-in (session) of the device.
ALTER TABLE user_session
    ADD COLUMN device_declared jsonb,
    ADD COLUMN device_report jsonb,
    ADD COLUMN device_report_at timestamp with time zone;
