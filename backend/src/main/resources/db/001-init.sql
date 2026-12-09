CREATE TABLE IF NOT EXISTS workbench_cases (
    id TEXT PRIMARY KEY,
    owner_id TEXT NOT NULL,
    active_resume_id TEXT,
    active_job_id TEXT,
    updated_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS workbench_cases_owner
    ON workbench_cases (owner_id, updated_at DESC);

CREATE TABLE IF NOT EXISTS resume_versions (
    id TEXT PRIMARY KEY,
    case_id TEXT NOT NULL REFERENCES workbench_cases (id),
    summary_json TEXT NOT NULL,
    blocks_json TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS job_snapshots (
    id TEXT PRIMARY KEY,
    case_id TEXT NOT NULL REFERENCES workbench_cases (id),
    snapshot_json TEXT NOT NULL
);
