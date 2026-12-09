CREATE TABLE IF NOT EXISTS match_advice (
    run_id TEXT PRIMARY KEY REFERENCES match_runs (id),
    revision INTEGER NOT NULL,
    report_json TEXT NOT NULL
);
