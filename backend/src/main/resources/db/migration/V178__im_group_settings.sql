-- Ordinary title or notice edits race with one another, but do not change the audience.
ALTER TABLE im_room ADD COLUMN settings_version bigint NOT NULL DEFAULT 1 CHECK(settings_version>0);
