-- V25: Daily checklist definitions and immutable business-date snapshots.

CREATE EXTENSION IF NOT EXISTS btree_gist;

CREATE TABLE IF NOT EXISTS discipline_daily_versions (
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    task_id UUID NOT NULL,
    title VARCHAR(120) NOT NULL CHECK (length(btrim(title)) > 0),
    valid_from DATE NOT NULL,
    valid_until DATE,
    archived_through DATE,
    PRIMARY KEY (user_id, task_id, valid_from),
    CHECK (valid_until IS NULL OR valid_until > valid_from),
    CHECK (archived_through IS NULL OR (archived_through >= valid_from
        AND (valid_until IS NULL OR archived_through < valid_until))),
    EXCLUDE USING gist (user_id WITH =, task_id WITH =, daterange(valid_from, valid_until) WITH &&)
);

CREATE INDEX IF NOT EXISTS discipline_daily_versions_dates_idx ON discipline_daily_versions
    USING gist (user_id, daterange(valid_from, valid_until));
CREATE INDEX IF NOT EXISTS discipline_daily_versions_archive_idx ON discipline_daily_versions
    ((coalesce(archived_through + 1, valid_from)), user_id);

CREATE TABLE IF NOT EXISTS discipline_day_items (
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    business_date DATE NOT NULL,
    task_id UUID NOT NULL,
    title VARCHAR(120) NOT NULL CHECK (length(btrim(title)) > 0),
    source VARCHAR(5) NOT NULL CHECK (source IN ('DAILY', 'ONCE')),
    completed BOOLEAN NOT NULL DEFAULT FALSE,
    completed_at TIMESTAMPTZ,
    skipped BOOLEAN NOT NULL DEFAULT FALSE,
    version BIGINT NOT NULL DEFAULT 1 CHECK (version > 0),
    PRIMARY KEY (user_id, business_date, task_id),
    CHECK (completed = (completed_at IS NOT NULL)),
    CHECK (NOT skipped OR NOT completed)
);
