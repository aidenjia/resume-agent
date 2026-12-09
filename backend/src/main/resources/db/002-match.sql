CREATE TABLE IF NOT EXISTS match_runs (
    id TEXT PRIMARY KEY,
    case_id TEXT NOT NULL REFERENCES workbench_cases (id),
    resume_version_id TEXT NOT NULL REFERENCES resume_versions (id),
    job_snapshot_id TEXT NOT NULL REFERENCES job_snapshots (id),
    status TEXT NOT NULL CHECK (status IN ('RUNNING', 'COMPLETED', 'FAILED')),
    report_json TEXT,
    message TEXT
);

CREATE INDEX IF NOT EXISTS match_runs_inputs
    ON match_runs (case_id, resume_version_id, job_snapshot_id);

CREATE UNIQUE INDEX IF NOT EXISTS match_runs_one_running
    ON match_runs (case_id, resume_version_id, job_snapshot_id) WHERE status = 'RUNNING';

CREATE TABLE IF NOT EXISTS match_run_events (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    run_id TEXT NOT NULL REFERENCES match_runs (id),
    type TEXT NOT NULL,
    tool_name TEXT,
    message TEXT
);

CREATE INDEX IF NOT EXISTS match_run_events_sequence ON match_run_events (run_id, id);
