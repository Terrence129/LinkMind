CREATE TABLE connector_credential (
    owner_id text NOT NULL,
    id uuid NOT NULL,
    application text NOT NULL,
    ciphertext text NOT NULL,
    PRIMARY KEY (owner_id,id)
);

ALTER TABLE app_connection
    DROP CONSTRAINT app_connection_auth_check,
    ADD COLUMN credential_id uuid,
    ADD COLUMN service_id text,
    ADD FOREIGN KEY (owner_id,credential_id) REFERENCES connector_credential(owner_id,id),
    ADD CHECK (auth IN ('OAUTH','TOKEN','NONE','API_KEY')),
    ADD CHECK ((auth='API_KEY' AND secret IS NULL AND service_id IS NOT NULL
                AND (credential_id IS NOT NULL) = (status<>'DISCONNECTED'))
           OR (auth<>'API_KEY' AND credential_id IS NULL AND service_id IS NULL)),
    ADD UNIQUE(owner_id,credential_id,service_id);
