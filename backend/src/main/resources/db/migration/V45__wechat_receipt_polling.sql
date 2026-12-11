ALTER TABLE wechat_inbox DROP COLUMN reviewed, ADD COLUMN checked_at timestamptz;
