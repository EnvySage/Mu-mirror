-- Persist the decision separately from legacy default axis rows created by a read.
ALTER TABLE users ADD COLUMN IF NOT EXISTS growth_axes_configured BOOLEAN NOT NULL DEFAULT FALSE;

-- Explicit edits and existing ledgers establish that the previous definitions are already in use.
UPDATE users AS u
SET growth_axes_configured = TRUE
WHERE NOT u.growth_axes_configured AND (
    EXISTS (SELECT 1 FROM growth_axes a WHERE a.user_id = u.id AND a.definition_version > 1)
    OR EXISTS (SELECT 1 FROM growth_entries e WHERE e.user_id = u.id)
);
