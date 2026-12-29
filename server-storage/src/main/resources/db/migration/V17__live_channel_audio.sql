-- Internet radio (big test 28. 12. 2026): the codec and bitrate of a source as the add-on reports them (FLAC, MP3 128 kb/s …).
ALTER TABLE live_channel ADD COLUMN audio_codec text, ADD COLUMN audio_bitrate integer;
