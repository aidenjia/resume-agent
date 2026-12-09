CREATE TABLE IF NOT EXISTS word_versions (
    id TEXT PRIMARY KEY,
    case_id TEXT NOT NULL REFERENCES workbench_cases (id),
    idempotency_key TEXT NOT NULL,
    request_hash TEXT NOT NULL,
    version_json TEXT NOT NULL,
    UNIQUE (case_id, idempotency_key)
);
