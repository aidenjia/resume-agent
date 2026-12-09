CREATE TABLE IF NOT EXISTS match_run_modes (
    run_id TEXT PRIMARY KEY REFERENCES match_runs (id),
    mode TEXT NOT NULL CHECK (mode IN ('OFFLINE', 'EXTERNAL'))
);
