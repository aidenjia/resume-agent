CREATE TABLE IF NOT EXISTS rewrite_reviews (
    run_id TEXT NOT NULL REFERENCES match_runs (id),
    suggestion_hash TEXT NOT NULL,
    version INTEGER NOT NULL CHECK (version > 0),
    decision TEXT NOT NULL CHECK (decision IN ('ACCEPTED', 'SKIPPED')),
    final_text TEXT,
    CHECK ((decision = 'ACCEPTED' AND final_text IS NOT NULL)
        OR (decision = 'SKIPPED' AND final_text IS NULL)),
    PRIMARY KEY (run_id, suggestion_hash)
);
