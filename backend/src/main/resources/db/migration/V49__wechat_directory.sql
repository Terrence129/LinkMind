ALTER TABLE wechat_thread
    ADD COLUMN available boolean NOT NULL DEFAULT true,
    ADD COLUMN last_observed_at timestamptz;
