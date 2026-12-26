-- The authority is the referencing message, not a signed URL or an external object ACL.
CREATE TABLE im_attachment (
    id uuid PRIMARY KEY,
    owner uuid NOT NULL REFERENCES user_account,
    name text NOT NULL,
    mime text NOT NULL,
    bytes bigint NOT NULL CHECK (bytes BETWEEN 1 AND 104857600),
    thumbnail bytea,
    bound boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX im_pending_uploads ON im_attachment(created_at) WHERE NOT bound;
CREATE TABLE im_attachment_part (
    id uuid NOT NULL REFERENCES im_attachment ON DELETE CASCADE,
    part int NOT NULL CHECK (part BETWEEN 0 AND 99),
    data bytea NOT NULL CHECK (octet_length(data) BETWEEN 1 AND 1048576),
    PRIMARY KEY (id, part)
);
ALTER TABLE im_attachment_part ALTER COLUMN data SET STORAGE EXTERNAL;
ALTER TABLE im_message_media ADD FOREIGN KEY (attachment_id) REFERENCES im_attachment;

CREATE FUNCTION im_bind_attachment() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE im_attachment SET bound=true WHERE id=NEW.attachment_id AND NOT bound;
    RETURN NEW;
END $$;
CREATE TRIGGER im_first_attachment AFTER INSERT ON im_message_media
    FOR EACH ROW EXECUTE FUNCTION im_bind_attachment();
