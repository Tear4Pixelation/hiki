PRAGMA foreign_keys=OFF;
BEGIN TRANSACTION;
CREATE TABLE pages(
    id TEXT PRIMARY KEY NOT NULL,
    parent_id TEXT,
    position TEXT NOT NULL,
    title TEXT NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0,
    deleted_at TEXT, description_of TEXT);
INSERT INTO pages VALUES('01a21344-467b-70eb-bbe8-ae41e1a4e7ac',NULL,'a0','Fixture page',0,NULL,NULL);
CREATE TABLE blocks(
    id TEXT PRIMARY KEY NOT NULL,
    page_id TEXT NOT NULL,
    position TEXT NOT NULL,
    text TEXT NOT NULL,
    text_version INTEGER NOT NULL DEFAULT 0,
    deleted INTEGER NOT NULL DEFAULT 0,
    text_device_id TEXT);
INSERT INTO blocks VALUES('01a21344-467d-72a8-b557-2e61f5721d45','01a21344-467b-70eb-bbe8-ae41e1a4e7ac','a0','Fixture block text',1,0,'01a21344-467b-70ec-a34b-f457b1d7c62a');
CREATE TABLE types(
    id TEXT PRIMARY KEY NOT NULL,
    name TEXT NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0, icon TEXT);
CREATE TABLE type_properties(
    id TEXT PRIMARY KEY NOT NULL,
    type_id TEXT NOT NULL,
    name TEXT NOT NULL,
    value_type TEXT NOT NULL,
    may_be_empty INTEGER NOT NULL,
    shareable INTEGER NOT NULL,
    default_value TEXT,
    position TEXT NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0, preview INTEGER NOT NULL DEFAULT 0, parent_id TEXT, preview_name TEXT, nested_into TEXT, formula TEXT);
CREATE TABLE type_memberships(
    id TEXT PRIMARY KEY NOT NULL,
    page_id TEXT NOT NULL,
    type_id TEXT NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0, position TEXT);
CREATE TABLE property_values(
    id TEXT PRIMARY KEY NOT NULL,
    page_id TEXT NOT NULL,
    path TEXT NOT NULL,
    property_id TEXT,
    instance_type_id TEXT,
    value TEXT NOT NULL,
    position TEXT,
    version INTEGER NOT NULL DEFAULT 0,
    device_id TEXT,
    deleted INTEGER NOT NULL DEFAULT 0,
    bulk_mark TEXT,
    bulk_previous TEXT, declared_type TEXT);
CREATE TABLE page_previews(
    id TEXT PRIMARY KEY NOT NULL,
    page_id TEXT NOT NULL,
    path TEXT NOT NULL,
    show INTEGER);
CREATE TABLE saved_views(
    id TEXT PRIMARY KEY NOT NULL,
    config TEXT NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0);
CREATE TABLE operations(
            server_sequence INTEGER PRIMARY KEY NOT NULL,
            operation_id TEXT NOT NULL UNIQUE,
            device_id TEXT NOT NULL,
            device_sequence INTEGER NOT NULL,
            author_id TEXT,
            received_at INTEGER NOT NULL,
            operation_json TEXT NOT NULL);
INSERT INTO operations VALUES(1,'01a21344-4681-724c-881a-04a2e15e5ada','01a21344-467b-70ec-a34b-f457b1d7c62a',1,'u:01a21344-45f9-70c6-8e98-112c90e42a31',1795619571469,'{"formatVersion":1,"operationId":"01a21344-4681-724c-881a-04a2e15e5ada","deviceId":"01a21344-467b-70ec-a34b-f457b1d7c62a","deviceSequence":1,"createdAt":"2026-11-25T15:12:51.329Z","changes":[{"kind":"page.create","pageId":"01a21344-467b-70eb-bbe8-ae41e1a4e7ac","parentId":null,"position":"a0","title":"Fixture page"},{"kind":"block.create","blockId":"01a21344-467d-72a8-b557-2e61f5721d45","pageId":"01a21344-467b-70eb-bbe8-ae41e1a4e7ac","position":"a0","text":"Fixture block text"}]}');
CREATE TABLE devices(
            device_id TEXT PRIMARY KEY NOT NULL,
            last_device_sequence INTEGER NOT NULL,
            compacted_device_sequence INTEGER NOT NULL DEFAULT 0, incarnation TEXT);
INSERT INTO devices VALUES('01a21344-467b-70ec-a34b-f457b1d7c62a',1,0,'01a21344-4646-77a2-bdb0-73e67c3bc8d2');
CREATE TABLE rejected_operations(
            operation_id TEXT PRIMARY KEY NOT NULL,
            device_id TEXT NOT NULL,
            device_sequence INTEGER NOT NULL,
            reason TEXT NOT NULL,
            detail TEXT NOT NULL,
            received_at INTEGER NOT NULL);
CREATE TABLE meta(key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL);
INSERT INTO meta VALUES('schema_version','16');
INSERT INTO meta VALUES('ops_version','20');
INSERT INTO meta VALUES('workspace_id','01a21344-461b-73b9-8f31-53cd1162d0a7');
INSERT INTO meta VALUES('server_device_id','01a21344-4640-7363-9c20-a3a8d74acd6a');
INSERT INTO meta VALUES('incarnation','01a21344-4646-77a2-bdb0-73e67c3bc8d2');
CREATE TABLE row_versions(
            entity_kind TEXT NOT NULL,
            entity_id TEXT NOT NULL,
            scope_kind TEXT NOT NULL,
            scope_id TEXT NOT NULL,
            changed_at INTEGER NOT NULL,
            PRIMARY KEY(entity_kind, entity_id));
INSERT INTO row_versions VALUES('page','01a21344-467b-70eb-bbe8-ae41e1a4e7ac','page','01a21344-467b-70eb-bbe8-ae41e1a4e7ac',1);
INSERT INTO row_versions VALUES('block','01a21344-467d-72a8-b557-2e61f5721d45','page','01a21344-467b-70eb-bbe8-ae41e1a4e7ac',1);
CREATE TABLE row_departures(
            entity_kind TEXT NOT NULL,
            entity_id TEXT NOT NULL,
            from_scope_kind TEXT NOT NULL,
            from_scope_id TEXT NOT NULL,
            at INTEGER NOT NULL);
CREATE TABLE replicas(
            id TEXT PRIMARY KEY NOT NULL,
            principal_key TEXT NOT NULL,
            device_id TEXT,
            mode TEXT NOT NULL,
            acked_generation INTEGER NOT NULL,
            pending_generation INTEGER,
            created_at INTEGER NOT NULL,
            last_feed_at INTEGER NOT NULL,
            last_through_sequence INTEGER NOT NULL DEFAULT 0,
            last_feed_rows INTEGER NOT NULL DEFAULT 0,
            last_feed_removals INTEGER NOT NULL DEFAULT 0,
            feed_count INTEGER NOT NULL DEFAULT 0);
CREATE TABLE replica_scopes(
            replica_id TEXT NOT NULL,
            generation INTEGER NOT NULL,
            scope_kind TEXT NOT NULL,
            scope_id TEXT NOT NULL, level TEXT,
            PRIMARY KEY(replica_id, generation, scope_kind, scope_id));
CREATE TABLE workspace_settings(key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL);
CREATE TABLE access_members(
            user_id TEXT PRIMARY KEY NOT NULL,
            role TEXT NOT NULL,
            added_by TEXT,
            added_at INTEGER NOT NULL);
CREATE TABLE access_entries(
            page_id TEXT NOT NULL,
            subject_kind TEXT NOT NULL,
            subject_id TEXT NOT NULL,
            level TEXT NOT NULL,
            set_by TEXT,
            set_at INTEGER NOT NULL, property_access TEXT,
            PRIMARY KEY(page_id, subject_kind, subject_id));
CREATE TABLE type_grants(
            type_id TEXT NOT NULL,
            subject_kind TEXT NOT NULL,
            subject_id TEXT NOT NULL,
            schema_level TEXT NOT NULL,
            pages_level TEXT NOT NULL,
            PRIMARY KEY(type_id, subject_kind, subject_id));
CREATE TABLE access_log(
            id INTEGER PRIMARY KEY,
            after_sequence INTEGER NOT NULL,
            actor TEXT NOT NULL,
            at INTEGER NOT NULL,
            command_json TEXT NOT NULL);
CREATE TABLE bulk_marks(
            mark TEXT PRIMARY KEY NOT NULL,
            type_id TEXT NOT NULL,
            property_id TEXT,
            page_id TEXT,
            row_count INTEGER NOT NULL);
CREATE TABLE access_group_members(group_id TEXT PRIMARY KEY NOT NULL, role TEXT NOT NULL, added_by TEXT, added_at INTEGER NOT NULL);
CREATE TABLE access_blocks(user_id TEXT PRIMARY KEY NOT NULL, blocked_by TEXT NOT NULL, blocked_at INTEGER NOT NULL, note TEXT);
CREATE TABLE access_agent_adders(
            subject_kind TEXT NOT NULL,
            subject_id TEXT NOT NULL,
            set_by TEXT,
            set_at INTEGER NOT NULL,
            PRIMARY KEY(subject_kind, subject_id));
CREATE TABLE access_agent_grants(
            agent_id TEXT PRIMARY KEY NOT NULL,
            level TEXT NOT NULL,
            set_by TEXT,
            set_at INTEGER NOT NULL);
CREATE TABLE moved_out(
            page_id TEXT PRIMARY KEY NOT NULL,
            move_id TEXT NOT NULL,
            target_id TEXT NOT NULL,
            at INTEGER NOT NULL);
CREATE INDEX pages_by_parent ON pages(parent_id, position, id);
CREATE INDEX blocks_by_page ON blocks(page_id, deleted, position, id);
CREATE INDEX type_properties_by_type ON type_properties(type_id);
CREATE INDEX type_memberships_by_type ON type_memberships(type_id, deleted);
CREATE INDEX type_memberships_by_page ON type_memberships(page_id);
CREATE INDEX property_values_by_page ON property_values(page_id, path);
CREATE INDEX property_values_by_instance_type ON property_values(instance_type_id, deleted);
CREATE INDEX property_values_by_bulk_mark ON property_values(bulk_mark);
CREATE INDEX page_previews_by_page ON page_previews(page_id);
CREATE INDEX row_versions_scope ON row_versions(scope_kind, scope_id, changed_at);
CREATE INDEX row_versions_changed ON row_versions(changed_at);
CREATE INDEX row_departures_at ON row_departures(from_scope_kind, from_scope_id, at);
CREATE INDEX row_departures_since ON row_departures(at);
CREATE INDEX access_entries_subject ON access_entries(subject_kind, subject_id);
COMMIT;
