CREATE TABLE location_catalogs (
    harness_id TEXT NOT NULL REFERENCES harnesses(id),
    directory TEXT NOT NULL,
    kind TEXT NOT NULL,
    items TEXT NOT NULL,
    PRIMARY KEY (harness_id, directory, kind)
);

-- Preserve the latest advertised commands at each location when upgrading.
INSERT OR REPLACE INTO location_catalogs
SELECT harness_id, directory, 'command', json_extract(catalog, '$.availableCommands')
FROM sessions WHERE json_type(catalog, '$.availableCommands')='array'
ORDER BY updated, id;
PRAGMA user_version=4;
