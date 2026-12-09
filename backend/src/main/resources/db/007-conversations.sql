CREATE TABLE IF NOT EXISTS conversation_turns (
    case_id TEXT NOT NULL REFERENCES workbench_cases (id),
    number INTEGER NOT NULL,
    id TEXT NOT NULL,
    question TEXT NOT NULL,
    answer TEXT NOT NULL,
    PRIMARY KEY (case_id, number),
    UNIQUE (case_id, id)
);
