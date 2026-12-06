-- V27: personal diary images stay outside the AI vault. Keep this in sync with schema.sql.
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_attribute
        WHERE attrelid = 'vault_items'::regclass AND attname = 'diary_record_id' AND NOT attisdropped
    ) THEN
        -- Older clients could submit arbitrary category strings. Preserve such files as ordinary assets.
        UPDATE vault_items SET category = 'note' WHERE category = 'diary';
    END IF;
END
$$;

ALTER TABLE vault_items
    ADD COLUMN IF NOT EXISTS diary_record_id BIGINT REFERENCES records(id) ON DELETE SET NULL,
    ADD COLUMN IF NOT EXISTS diary_proposal_id UUID REFERENCES assistant_actions(id) ON DELETE SET NULL
        DEFERRABLE INITIALLY DEFERRED,
    ADD COLUMN IF NOT EXISTS diary_saved_at TIMESTAMPTZ;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conrelid = 'vault_items'::regclass AND conname = 'ck_vault_diary_attachment'
    ) THEN
        ALTER TABLE vault_items ADD CONSTRAINT ck_vault_diary_attachment CHECK (
            (category IS DISTINCT FROM 'diary' AND diary_record_id IS NULL
                AND diary_proposal_id IS NULL AND diary_saved_at IS NULL)
            OR (category IS NOT DISTINCT FROM 'diary' AND digest_status = 'skipped'
                AND NOT payment_receipt AND source_chunk_id IS NULL AND mime IN ('image/png', 'image/webp')
                AND (diary_record_id IS NULL OR diary_saved_at IS NOT NULL)
                AND (diary_proposal_id IS NULL OR diary_saved_at IS NULL))
        );
    END IF;
END
$$;

CREATE INDEX IF NOT EXISTS idx_vault_diary_record
    ON vault_items(diary_record_id, user_id) WHERE diary_record_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_vault_diary_proposal
    ON vault_items(diary_proposal_id, user_id) WHERE diary_proposal_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_vault_diary_expiration
    ON vault_items(created_at, id)
    WHERE category = 'diary' AND diary_saved_at IS NULL AND deleted_at IS NULL;

-- Keep the foreign key restrictive so legacy hard-delete code cannot remove a live diary image.
CREATE TABLE IF NOT EXISTS vault_thumbnails (
    vault_item_id BIGINT PRIMARY KEY REFERENCES vault_items(id),
    data BYTEA NOT NULL CHECK (octet_length(data) BETWEEN 1 AND 307200)
);

CREATE OR REPLACE VIEW mirror_ai.vault_metadata WITH (security_barrier = true) AS
SELECT id, user_id, original_name, mime, size_bytes, category, description, digest_status, created_at
FROM vault_items
WHERE deleted_at IS NULL AND category IS DISTINCT FROM 'diary';
