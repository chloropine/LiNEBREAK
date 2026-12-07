CREATE TABLE project_tombstones (
    harness_id TEXT NOT NULL REFERENCES harnesses(id),
    directory TEXT NOT NULL,
    PRIMARY KEY (harness_id, directory)
);
ALTER TABLE sessions ADD COLUMN gateway_created INTEGER NOT NULL DEFAULT 0;
PRAGMA user_version=5;
