PRAGMA foreign_keys=OFF;
BEGIN TRANSACTION;
CREATE TABLE pages(
    id TEXT PRIMARY KEY NOT NULL,
    parent_id TEXT,
    position TEXT NOT NULL,
    title TEXT NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0,
    deleted_at TEXT, description_of TEXT);
INSERT INTO pages VALUES('01a21f49-1945-7516-a653-034865e64a17',NULL,'a0','Fixture page',0,NULL,NULL);
CREATE TABLE blocks(
    id TEXT PRIMARY KEY NOT NULL,
    page_id TEXT NOT NULL,
    position TEXT NOT NULL,
    text TEXT NOT NULL,
    text_version INTEGER NOT NULL DEFAULT 0,
    deleted INTEGER NOT NULL DEFAULT 0,
    text_device_id TEXT,
    text_state TEXT);
INSERT INTO blocks VALUES('01a21f49-1945-7517-a85c-f7243f8e7502','01a21f49-1945-7516-a653-034865e64a17','a0','Fixture block text (typed)',2,0,'01a21f49-1945-7518-87dd-b6e28c70ba83','AQECJDAxYTIxZjQ5LTE5NDUtNzUxOC04N2RkLWI2ZTI4YzcwYmE4MwRzZWVkAgGAgICAEBIARml4dHVyZSBibG9jayB0ZXh0AAAIAQGRgICAECAodHlwZWQp');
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
INSERT INTO operations VALUES(1,'01a21f49-194b-75bd-9fef-899e6183e1bb','01a21f49-1945-7518-87dd-b6e28c70ba83',1,'u:01a21f49-18bf-74e1-8a05-7bcc4f7119c5',1795821214179,'{"formatVersion":1,"operationId":"01a21f49-194b-75bd-9fef-899e6183e1bb","deviceId":"01a21f49-1945-7518-87dd-b6e28c70ba83","deviceSequence":1,"createdAt":"2026-11-27T23:13:34.027Z","changes":[{"kind":"page.create","pageId":"01a21f49-1945-7516-a653-034865e64a17","parentId":null,"position":"a0","title":"Fixture page"},{"kind":"block.create","blockId":"01a21f49-1945-7517-a85c-f7243f8e7502","pageId":"01a21f49-1945-7516-a653-034865e64a17","position":"a0","text":"Fixture block text"}]}');
INSERT INTO operations VALUES(2,'01a21f49-1a40-7609-a2b3-d427e7683517','01a21f49-1945-7518-87dd-b6e28c70ba83',2,'u:01a21f49-18bf-74e1-8a05-7bcc4f7119c5',1795821214286,'{"formatVersion":1,"operationId":"01a21f49-1a40-7609-a2b3-d427e7683517","deviceId":"01a21f49-1945-7518-87dd-b6e28c70ba83","deviceSequence":2,"createdAt":"2026-11-27T23:13:34.272Z","changes":[{"kind":"block.textDelta","blockId":"01a21f49-1945-7517-a85c-f7243f8e7502","delta":{"seed":1,"inserts":[{"id":{"replica":"01a21f49-1945-7518-87dd-b6e28c70ba83","clock":0},"originLeft":{"replica":"seed","clock":4294967313},"originRight":null,"text":" (typed)"}],"deletes":[]}}]}');
CREATE TABLE devices(
            device_id TEXT PRIMARY KEY NOT NULL,
            last_device_sequence INTEGER NOT NULL,
            compacted_device_sequence INTEGER NOT NULL DEFAULT 0, incarnation TEXT);
INSERT INTO devices VALUES('01a21f49-1945-7518-87dd-b6e28c70ba83',2,0,'01a21f49-1911-7730-92f8-d4d59c812f54');
CREATE TABLE rejected_operations(
            operation_id TEXT PRIMARY KEY NOT NULL,
            device_id TEXT NOT NULL,
            device_sequence INTEGER NOT NULL,
            reason TEXT NOT NULL,
            detail TEXT NOT NULL,
            received_at INTEGER NOT NULL);
CREATE TABLE meta(key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL);
INSERT INTO meta VALUES('schema_version','18');
INSERT INTO meta VALUES('ops_version','21');
INSERT INTO meta VALUES('workspace_id','01a21f49-18df-76ff-a067-e4e97604b969');
INSERT INTO meta VALUES('server_device_id','01a21f49-1909-7250-8863-33b8f7d9432f');
INSERT INTO meta VALUES('incarnation','01a21f49-1911-7730-92f8-d4d59c812f54');
CREATE TABLE row_versions(
            entity_kind TEXT NOT NULL,
            entity_id TEXT NOT NULL,
            scope_kind TEXT NOT NULL,
            scope_id TEXT NOT NULL,
            changed_at INTEGER NOT NULL,
            PRIMARY KEY(entity_kind, entity_id));
INSERT INTO row_versions VALUES('page','01a21f49-1945-7516-a653-034865e64a17','page','01a21f49-1945-7516-a653-034865e64a17',1);
INSERT INTO row_versions VALUES('block','01a21f49-1945-7517-a85c-f7243f8e7502','page','01a21f49-1945-7516-a653-034865e64a17',2);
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
CREATE TABLE file_blobs(
            sha256 TEXT PRIMARY KEY NOT NULL,
            bytes BLOB NOT NULL,
            byte_size INTEGER NOT NULL);
CREATE TABLE files(
            id TEXT PRIMARY KEY NOT NULL,
            state TEXT NOT NULL,
            sha256 TEXT,
            nonce TEXT,
            mime TEXT NOT NULL DEFAULT '',
            width INTEGER NOT NULL DEFAULT 0,
            height INTEGER NOT NULL DEFAULT 0,
            animated INTEGER NOT NULL DEFAULT 0,
            byte_size INTEGER NOT NULL DEFAULT 0,
            created_by TEXT,
            created_at INTEGER NOT NULL,
            ever_referenced INTEGER NOT NULL DEFAULT 0,
            unreferenced_since INTEGER);
CREATE TABLE file_variants(
            file_id TEXT NOT NULL,
            width INTEGER NOT NULL,
            height INTEGER NOT NULL,
            mime TEXT NOT NULL,
            bytes BLOB NOT NULL,
            PRIMARY KEY(file_id, width));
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
CREATE INDEX files_by_sha256 ON files(sha256);
COMMIT;
