CREATE TABLE credentials(hash BLOB PRIMARY KEY, username TEXT NOT NULL, device TEXT NOT NULL, revoked INTEGER NOT NULL DEFAULT 0);
CREATE TABLE pairing(hash BLOB PRIMARY KEY, expires INTEGER NOT NULL, username TEXT NOT NULL, device TEXT NOT NULL);
CREATE TABLE secrets(name TEXT PRIMARY KEY, value BLOB NOT NULL);
INSERT INTO secrets VALUES('cursor',randomblob(32));
CREATE TABLE harnesses(id TEXT PRIMARY KEY, descriptor TEXT NOT NULL, installed INTEGER NOT NULL);
CREATE TABLE projects(id TEXT PRIMARY KEY, harness_id TEXT NOT NULL REFERENCES harnesses, directory TEXT NOT NULL, UNIQUE(harness_id,directory));
CREATE TABLE sessions(
 id TEXT PRIMARY KEY, harness_id TEXT NOT NULL REFERENCES harnesses, project_id TEXT NOT NULL REFERENCES projects,
 directory TEXT NOT NULL, title TEXT NOT NULL, created INTEGER NOT NULL, updated INTEGER NOT NULL,
 idle INTEGER, viewed INTEGER, archived INTEGER, active TEXT
);
CREATE INDEX session_list ON sessions(harness_id,updated DESC,id DESC);
CREATE TABLE messages(
 seq INTEGER PRIMARY KEY AUTOINCREMENT, session_id TEXT NOT NULL REFERENCES sessions ON DELETE CASCADE,
 id TEXT NOT NULL, body TEXT NOT NULL, UNIQUE(session_id,id)
);
CREATE TABLE parts(
 session_id TEXT NOT NULL, message_id TEXT NOT NULL, ordinal INTEGER NOT NULL,
 id TEXT NOT NULL, text TEXT NOT NULL, PRIMARY KEY(session_id,message_id,ordinal),
 FOREIGN KEY(session_id,message_id) REFERENCES messages(session_id,id) ON DELETE CASCADE
);
PRAGMA user_version=1;
