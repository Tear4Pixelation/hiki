PRAGMA foreign_keys=OFF;
BEGIN TRANSACTION;
CREATE TABLE pages(
    id TEXT PRIMARY KEY NOT NULL,
    parent_id TEXT,
    position TEXT NOT NULL,
    title TEXT NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0,
    deleted_at TEXT, description_of TEXT);
INSERT INTO pages VALUES('01a222f6-e26a-764b-b32f-8b3bdf2329ab',NULL,'a0','Fixture page',0,NULL,NULL);
CREATE TABLE blocks(
    id TEXT PRIMARY KEY NOT NULL,
    page_id TEXT NOT NULL,
    position TEXT NOT NULL,
    text TEXT NOT NULL,
    text_version INTEGER NOT NULL DEFAULT 0,
    deleted INTEGER NOT NULL DEFAULT 0,
    text_device_id TEXT,
    text_state TEXT,
    reseeded_at INTEGER);
INSERT INTO blocks VALUES('01a222f6-e26a-764c-8183-fbe07a1ecc9a','01a222f6-e26a-764b-b32f-8b3bdf2329ab','a0','Fixture block text (typed)',2,0,'01a222f6-e26b-7683-b030-316f19a09aa4','AQECJDAxYTIyMmY2LWUyNmItNzY4My1iMDMwLTMxNmYxOWEwOWFhNARzZWVkAgGAgICAEBIARml4dHVyZSBibG9jayB0ZXh0AAAIAQGRgICAECAodHlwZWQp',NULL);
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
CREATE TABLE comment_threads(
    id TEXT PRIMARY KEY NOT NULL,
    page_id TEXT NOT NULL,
    block_id TEXT,
    data TEXT NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0);
CREATE TABLE comments(
    id TEXT PRIMARY KEY NOT NULL,
    thread_id TEXT NOT NULL,
    page_id TEXT NOT NULL,
    data TEXT NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0);
CREATE TABLE operations(
            server_sequence INTEGER PRIMARY KEY NOT NULL,
            operation_id TEXT NOT NULL UNIQUE,
            device_id TEXT NOT NULL,
            device_sequence INTEGER NOT NULL,
            author_id TEXT,
            received_at INTEGER NOT NULL,
            operation_json TEXT NOT NULL);
INSERT INTO operations VALUES(1,'01a222f6-e270-739e-8002-aaa09f02809d','01a222f6-e26b-7683-b030-316f19a09aa4',1,'u:01a222f6-e1e3-705f-9586-cb462885b9cd',1795882935063,'{"formatVersion":1,"operationId":"01a222f6-e270-739e-8002-aaa09f02809d","deviceId":"01a222f6-e26b-7683-b030-316f19a09aa4","deviceSequence":1,"createdAt":"2026-11-28T16:22:14.896Z","changes":[{"kind":"page.create","pageId":"01a222f6-e26a-764b-b32f-8b3bdf2329ab","parentId":null,"position":"a0","title":"Fixture page"},{"kind":"block.create","blockId":"01a222f6-e26a-764c-8183-fbe07a1ecc9a","pageId":"01a222f6-e26a-764b-b32f-8b3bdf2329ab","position":"a0","text":"Fixture block text"}]}');
INSERT INTO operations VALUES(2,'01a222f6-e381-73a9-ab9a-08a2db4a269c','01a222f6-e26b-7683-b030-316f19a09aa4',2,'u:01a222f6-e1e3-705f-9586-cb462885b9cd',1795882935185,'{"formatVersion":1,"operationId":"01a222f6-e381-73a9-ab9a-08a2db4a269c","deviceId":"01a222f6-e26b-7683-b030-316f19a09aa4","deviceSequence":2,"createdAt":"2026-11-28T16:22:15.169Z","changes":[{"kind":"block.textDelta","blockId":"01a222f6-e26a-764c-8183-fbe07a1ecc9a","delta":{"seed":1,"inserts":[{"id":{"replica":"01a222f6-e26b-7683-b030-316f19a09aa4","clock":0},"originLeft":{"replica":"seed","clock":4294967313},"originRight":null,"text":" (typed)"}],"deletes":[]}}]}');
CREATE TABLE devices(
            device_id TEXT PRIMARY KEY NOT NULL,
            last_device_sequence INTEGER NOT NULL,
            compacted_device_sequence INTEGER NOT NULL DEFAULT 0, incarnation TEXT, author_id TEXT);
INSERT INTO devices VALUES('01a222f6-e26b-7683-b030-316f19a09aa4',2,0,'01a222f6-e238-71d9-907e-fc744c771b90','u:01a222f6-e1e3-705f-9586-cb462885b9cd');
CREATE TABLE rejected_operations(
            operation_id TEXT PRIMARY KEY NOT NULL,
            device_id TEXT NOT NULL,
            device_sequence INTEGER NOT NULL,
            reason TEXT NOT NULL,
            detail TEXT NOT NULL,
            received_at INTEGER NOT NULL);
CREATE TABLE meta(key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL);
INSERT INTO meta VALUES('schema_version','21');
INSERT INTO meta VALUES('ops_version','23');
INSERT INTO meta VALUES('workspace_id','01a222f6-e208-7015-af24-451f65d93852');
INSERT INTO meta VALUES('server_device_id','01a222f6-e232-75ce-b264-b99c9e326add');
INSERT INTO meta VALUES('incarnation','01a222f6-e238-71d9-907e-fc744c771b90');
CREATE TABLE row_versions(
            entity_kind TEXT NOT NULL,
            entity_id TEXT NOT NULL,
            scope_kind TEXT NOT NULL,
            scope_id TEXT NOT NULL,
            changed_at INTEGER NOT NULL,
            PRIMARY KEY(entity_kind, entity_id));
INSERT INTO row_versions VALUES('page','01a222f6-e26a-764b-b32f-8b3bdf2329ab','page','01a222f6-e26a-764b-b32f-8b3bdf2329ab',1);
INSERT INTO row_versions VALUES('block','01a222f6-e26a-764c-8183-fbe07a1ecc9a','page','01a222f6-e26a-764b-b32f-8b3bdf2329ab',2);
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
CREATE TABLE sequence_times(
            minute INTEGER PRIMARY KEY NOT NULL,
            first_sequence INTEGER NOT NULL);
INSERT INTO sequence_times VALUES(29931382,1);
CREATE TABLE page_activity(
            page_id TEXT NOT NULL,
            author_id TEXT NOT NULL,
            bucket_start INTEGER NOT NULL,
            operations INTEGER NOT NULL,
            chars_inserted INTEGER NOT NULL,
            chars_deleted INTEGER NOT NULL,
            PRIMARY KEY(page_id, author_id, bucket_start));
CREATE TABLE text_epochs(
            target TEXT NOT NULL,
            seed_version INTEGER NOT NULL,
            reseeded_at INTEGER NOT NULL,
            old_state TEXT NOT NULL,
            at_sequence INTEGER NOT NULL,
            at_time INTEGER NOT NULL,
            PRIMARY KEY(target, seed_version));
CREATE INDEX pages_by_parent ON pages(parent_id, position, id);
CREATE INDEX blocks_by_page ON blocks(page_id, deleted, position, id);
CREATE INDEX type_properties_by_type ON type_properties(type_id);
CREATE INDEX type_memberships_by_type ON type_memberships(type_id, deleted);
CREATE INDEX type_memberships_by_page ON type_memberships(page_id);
CREATE INDEX property_values_by_page ON property_values(page_id, path);
CREATE INDEX property_values_by_instance_type ON property_values(instance_type_id, deleted);
CREATE INDEX property_values_by_bulk_mark ON property_values(bulk_mark);
CREATE INDEX page_previews_by_page ON page_previews(page_id);
CREATE INDEX comment_threads_by_page ON comment_threads(page_id);
CREATE INDEX comment_threads_by_block ON comment_threads(block_id);
CREATE INDEX comments_by_thread ON comments(thread_id);
CREATE INDEX comments_by_page ON comments(page_id);
CREATE INDEX row_versions_scope ON row_versions(scope_kind, scope_id, changed_at);
CREATE INDEX row_versions_changed ON row_versions(changed_at);
CREATE INDEX row_departures_at ON row_departures(from_scope_kind, from_scope_id, at);
CREATE INDEX row_departures_since ON row_departures(at);
CREATE INDEX access_entries_subject ON access_entries(subject_kind, subject_id);
CREATE INDEX files_by_sha256 ON files(sha256);
CREATE INDEX page_activity_bucket ON page_activity(bucket_start);
CREATE INDEX text_epochs_time ON text_epochs(at_time);
COMMIT;
