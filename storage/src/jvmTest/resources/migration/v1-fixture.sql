-- A client database as M1 (schema version 1) wrote it. Never edit: it is the input of the migration test.
-- Statements are separated by a semicolon at the end of a line.
CREATE TABLE pages(
                    id TEXT PRIMARY KEY NOT NULL,
                    parent_id TEXT,
                    position TEXT NOT NULL,
                    title TEXT NOT NULL,
                    deleted INTEGER NOT NULL DEFAULT 0);
CREATE TABLE blocks(
                    id TEXT PRIMARY KEY NOT NULL,
                    page_id TEXT NOT NULL,
                    position TEXT NOT NULL,
                    text TEXT NOT NULL,
                    text_version INTEGER NOT NULL DEFAULT 0,
                    deleted INTEGER NOT NULL DEFAULT 0);
CREATE INDEX blocks_by_page ON blocks(page_id, deleted, position, id);
CREATE TABLE outbox(
                    sequence INTEGER PRIMARY KEY AUTOINCREMENT,
                    operation_id TEXT NOT NULL UNIQUE,
                    operation_json TEXT NOT NULL);
CREATE TABLE sync_state(key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL);
CREATE TABLE device(key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL);
INSERT INTO pages(id, parent_id, position, title, deleted) VALUES
    ('0193a5c4-0000-7000-8000-000000000001', NULL, 'a0', 'Home', 0),
    ('0193a5c4-0000-7000-8000-000000000002', '0193a5c4-0000-7000-8000-000000000001', 'a0', 'Child', 0),
    ('0193a5c4-0000-7000-8000-000000000003', NULL, 'a1', 'Old trash', 1);
INSERT INTO blocks(id, page_id, position, text, text_version, deleted) VALUES
    ('0193a5c4-0000-7000-8000-000000000011', '0193a5c4-0000-7000-8000-000000000001', 'a0', '# Home', 0, 0),
    ('0193a5c4-0000-7000-8000-000000000012', '0193a5c4-0000-7000-8000-000000000001', 'a1', 'some **bold** text', 0, 0),
    ('0193a5c4-0000-7000-8000-000000000013', '0193a5c4-0000-7000-8000-000000000001', 'a2', 'deleted block', 0, 1);
INSERT INTO device(key, value) VALUES ('device_id', '0193a5c4-0000-7000-8000-0000000000dd');
PRAGMA user_version = 1;
