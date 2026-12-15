-- No existing session is opted into unattended delivery on upgrade.
ALTER TABLE channel_connection ADD COLUMN douyin_background boolean NOT NULL DEFAULT false;
ALTER TABLE channel_event ADD COLUMN send_detail text;
