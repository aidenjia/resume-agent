CREATE TABLE IF NOT EXISTS confirmed_facts (
    id TEXT PRIMARY KEY,
    owner_id TEXT NOT NULL,
    source_case_id TEXT NOT NULL,
    source_run_id TEXT NOT NULL,
    source_requirement_id TEXT NOT NULL,
    source_advice_revision INTEGER NOT NULL,
    source_requirement_text TEXT NOT NULL,
    source_text TEXT NOT NULL,
    text TEXT NOT NULL,
    version INTEGER NOT NULL,
    revoked INTEGER NOT NULL DEFAULT 0,
    updated_at INTEGER NOT NULL,
    UNIQUE (owner_id, source_case_id, source_run_id, source_requirement_id)
);

CREATE INDEX IF NOT EXISTS confirmed_facts_owner
    ON confirmed_facts (owner_id, revoked, updated_at);
