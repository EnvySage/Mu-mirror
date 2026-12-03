-- Personal statement history. Pending revisions use assistant_actions.
ALTER TABLE user_terms
    ADD COLUMN IF NOT EXISTS version BIGINT NOT NULL DEFAULT 1,
    ADD COLUMN IF NOT EXISTS origin TEXT NOT NULL DEFAULT 'legacy_unknown',
    ADD COLUMN IF NOT EXISTS source_content_version BIGINT;
UPDATE user_terms t
SET origin = 'diary', source_content_version = c.content_version
FROM chunks c
WHERE t.origin = 'legacy_unknown' AND c.id=t.source_chunk_id AND c.record_id=t.source_record_id
  AND c.user_id=t.user_id AND c.content_version=1;

CREATE TABLE IF NOT EXISTS user_term_versions (
    term_id BIGINT NOT NULL REFERENCES user_terms(id) ON DELETE CASCADE,
    version BIGINT NOT NULL,
    user_id UUID NOT NULL,
    term TEXT NOT NULL,
    aliases JSONB NOT NULL,
    description TEXT NOT NULL,
    origin TEXT NOT NULL,
    source_chunk_id BIGINT,
    source_record_id BIGINT,
    source_content_version BIGINT,
    valid_from TIMESTAMPTZ NOT NULL,
    valid_until TIMESTAMPTZ,
    PRIMARY KEY (term_id, version)
);
CREATE INDEX IF NOT EXISTS idx_user_term_versions_owner_time
    ON user_term_versions(user_id, valid_from, valid_until);
INSERT INTO user_term_versions
    (term_id, version, user_id, term, aliases, description, origin, source_chunk_id, source_record_id, source_content_version, valid_from)
SELECT id, version, user_id, term, COALESCE(aliases, '[]'::jsonb), description, origin,
       source_chunk_id, source_record_id, source_content_version, now()
FROM user_terms WHERE status = 'confirmed'
ON CONFLICT DO NOTHING;

CREATE OR REPLACE FUNCTION track_user_term_version() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    changed_at TIMESTAMPTZ := clock_timestamp();
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF ROW(OLD.term, OLD.aliases, OLD.description, OLD.status, OLD.origin, OLD.source_content_version)
           IS NOT DISTINCT FROM ROW(NEW.term, NEW.aliases, NEW.description, NEW.status, NEW.origin, NEW.source_content_version) THEN
            RETURN NEW;
        END IF;
        IF OLD.status = 'confirmed' AND
           current_setting('mirror.glossary_user_write', true) IS DISTINCT FROM 'on' THEN
            RAISE EXCEPTION 'confirmed glossary term requires user authorization';
        END IF;
        NEW.version := OLD.version + 1;
        UPDATE user_term_versions SET valid_until = changed_at
        WHERE term_id = OLD.id AND version = OLD.version AND valid_until IS NULL;
    END IF;
    IF NEW.status = 'confirmed' THEN
        INSERT INTO user_term_versions
            (term_id, version, user_id, term, aliases, description, origin, source_chunk_id, source_record_id, source_content_version, valid_from)
        VALUES (NEW.id, NEW.version, NEW.user_id, NEW.term, COALESCE(NEW.aliases, '[]'::jsonb), NEW.description,
                NEW.origin, NEW.source_chunk_id, NEW.source_record_id, NEW.source_content_version, changed_at);
    END IF;
    RETURN NEW;
END $$;
DROP TRIGGER IF EXISTS track_user_term_version ON user_terms;
-- The row must exist before recording the initial version (foreign key).
CREATE TRIGGER track_user_term_version AFTER INSERT ON user_terms
    FOR EACH ROW EXECUTE FUNCTION track_user_term_version();
DROP TRIGGER IF EXISTS track_user_term_update ON user_terms;
CREATE TRIGGER track_user_term_update BEFORE UPDATE ON user_terms
    FOR EACH ROW EXECUTE FUNCTION track_user_term_version();

CREATE OR REPLACE VIEW mirror_ai.glossary_terms WITH (security_barrier = true) AS
SELECT t.id, t.user_id, t.term, t.aliases, t.description, t.query_hit_count, t.last_confirmed_at
FROM user_terms t
WHERE t.status = 'confirmed' AND (
    t.origin = 'manual' OR (
        t.origin = 'diary' AND EXISTS (
            SELECT 1 FROM mirror_ai.record_chunks c
            JOIN chunks src ON src.id=c.chunk_id AND src.user_id=c.user_id
            WHERE c.user_id = t.user_id AND c.record_id = t.source_record_id AND c.chunk_id = t.source_chunk_id
              AND src.content_version=t.source_content_version
        )
    )
);

CREATE OR REPLACE VIEW mirror_ai.glossary_term_history WITH (security_barrier = true) AS
SELECT v.term_id AS id, v.user_id, v.term, v.aliases, v.description, 0 AS query_hit_count,
       v.valid_from AS last_confirmed_at, v.valid_from, v.valid_until
FROM user_term_versions v
WHERE v.origin = 'manual' OR (
    v.origin = 'diary' AND EXISTS (
        SELECT 1 FROM mirror_ai.record_chunks c
        JOIN chunks src ON src.id=c.chunk_id AND src.user_id=c.user_id
        WHERE c.user_id = v.user_id AND c.record_id = v.source_record_id AND c.chunk_id = v.source_chunk_id
          AND src.content_version=v.source_content_version
    )
);

CREATE TABLE IF NOT EXISTS chat_memory_versions (
    memory_id UUID NOT NULL REFERENCES chat_memories(id) ON DELETE CASCADE,
    version BIGINT NOT NULL,
    content TEXT NOT NULL,
    kind VARCHAR(30) NOT NULL,
    event_date DATE,
    expires_at TIMESTAMPTZ,
    valid_from TIMESTAMPTZ NOT NULL,
    valid_until TIMESTAMPTZ,
    PRIMARY KEY (memory_id, version)
);
INSERT INTO chat_memory_versions(memory_id, version, content, kind, event_date, expires_at, valid_from)
SELECT id, version, content, kind, event_date, expires_at, now()
FROM chat_memories WHERE state = 'ACTIVE'
ON CONFLICT DO NOTHING;

CREATE OR REPLACE FUNCTION track_chat_memory_version() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    changed_at TIMESTAMPTZ := clock_timestamp();
BEGIN
    IF NEW.state = 'FORGOTTEN' THEN
        DELETE FROM chat_memory_versions WHERE memory_id = NEW.id;
    ELSIF TG_OP = 'INSERT' OR NEW.version IS DISTINCT FROM OLD.version THEN
        UPDATE chat_memory_versions SET valid_until = changed_at
        WHERE memory_id = NEW.id AND valid_until IS NULL;
        INSERT INTO chat_memory_versions(memory_id, version, content, kind, event_date, expires_at, valid_from)
        VALUES(NEW.id, NEW.version, NEW.content, NEW.kind, NEW.event_date, NEW.expires_at, changed_at);
    END IF;
    RETURN NEW;
END $$;
DROP TRIGGER IF EXISTS track_chat_memory_version ON chat_memories;
CREATE TRIGGER track_chat_memory_version AFTER INSERT OR UPDATE OF version, state ON chat_memories
    FOR EACH ROW EXECUTE FUNCTION track_chat_memory_version();

CREATE OR REPLACE VIEW mirror_ai.chat_memory_history WITH (security_barrier = true) AS
SELECT cm.id, cm.user_id, v.content, v.kind, cm.source_date, v.event_date, v.expires_at,
       v.valid_from, v.valid_until
FROM chat_memory_versions v JOIN chat_memories cm ON cm.id=v.memory_id
WHERE cm.state='ACTIVE'
  AND jsonb_typeof(cm.source_message_ids)='array'
  AND jsonb_array_length(cm.source_message_ids)>0
  AND NOT EXISTS (
    SELECT 1 FROM jsonb_array_elements_text(cm.source_message_ids) refs(value)
    WHERE NOT EXISTS (
      SELECT 1 FROM mirror_ai.chat_history h
      WHERE h.user_id=cm.user_id AND h.session_id=cm.source_session_id
        AND h.role='user' AND h.id::text=refs.value
    )
  );

-- Match the reader grants already in use for the current glossary view.
DO $$
DECLARE
    reader RECORD;
BEGIN
    FOR reader IN SELECT DISTINCT grantee FROM information_schema.role_table_grants
                  WHERE table_schema = 'mirror_ai' AND table_name = 'glossary_terms'
                    AND privilege_type = 'SELECT' AND grantee <> CURRENT_USER
    LOOP
        EXECUTE format('GRANT SELECT ON mirror_ai.glossary_term_history TO %I', reader.grantee);
        EXECUTE format('GRANT SELECT ON mirror_ai.chat_memory_history TO %I', reader.grantee);
    END LOOP;
END $$;
