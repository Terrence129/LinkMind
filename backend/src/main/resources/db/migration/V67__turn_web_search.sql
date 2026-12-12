-- Existing and non-composer turns carry no public-web grant.
ALTER TABLE conversation_turn ADD COLUMN web_search varchar(8)
    CHECK (web_search IN ('AUTO', 'SEARCH', 'OFF'));
