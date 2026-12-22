PRAGMA foreign_keys=OFF;
BEGIN TRANSACTION;
CREATE TABLE pages(
    id TEXT PRIMARY KEY NOT NULL,
    parent_id TEXT,
    position TEXT NOT NULL,
    title TEXT NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0,
    deleted_at TEXT, description_of TEXT, title_version INTEGER NOT NULL DEFAULT 0, title_state TEXT, layout TEXT);
INSERT INTO pages VALUES('01a24260-4866-71ad-a261-3fbb5704dc00',NULL,'a0','Fixture page (typed)',0,NULL,NULL,2,'AQECJDAxYTI0MjYwLTQ4NjgtNzAxMy04YWNmLWRlZTUwZTc0MTViYwRzZWVkAgGAgICAEAwARml4dHVyZSBwYWdlAAAIAQGLgICAECAodHlwZWQp',NULL);
INSERT INTO pages VALUES('01a24260-4a51-73a1-9f72-bcf808f1f3ee',NULL,'a9','Fixture canvas',0,NULL,NULL,1,NULL,'canvas');
CREATE TABLE blocks(
    id TEXT PRIMARY KEY NOT NULL,
    page_id TEXT NOT NULL,
    position TEXT NOT NULL,
    text TEXT NOT NULL,
    text_version INTEGER NOT NULL DEFAULT 0,
    deleted INTEGER NOT NULL DEFAULT 0,
    text_device_id TEXT,
    text_state TEXT,
    reseeded_at INTEGER, canvas TEXT);
INSERT INTO blocks VALUES('01a24260-4868-7012-af56-69939f28e699','01a24260-4866-71ad-a261-3fbb5704dc00','a0','Fixture block text',3,0,'01a24260-4868-7013-8acf-dee50e7415bc','AQECJDAxYTI0MjYwLTQ4NjgtNzAxMy04YWNmLWRlZTUwZTc0MTViYwRzZWVkAgGAgICAEBIARml4dHVyZSBibG9jayB0ZXh0AAAIBQGRgICAEA==',NULL,NULL);
INSERT INTO blocks VALUES('01a24260-4a25-7072-88a5-44e54813f25b','01a24260-4866-71ad-a261-3fbb5704dc00','a5',' (typed)',1,0,'01a24260-4868-7013-8acf-dee50e7415bc','AQEBJDAxYTI0MjYwLTQ4NjgtNzAxMy04YWNmLWRlZTUwZTc0MTViYwEAAAgAICh0eXBlZCk=',NULL,NULL);
INSERT INTO blocks VALUES('01a24260-4a51-73a2-afbd-847ead20ca92','01a24260-4a51-73a1-9f72-bcf808f1f3ee','a0','Fixture card',1,0,'01a24260-4868-7013-8acf-dee50e7415bc',NULL,NULL,'{"at":{"x":40.0,"y":80.0},"color":"amber","kind":"text","z":"a0"}');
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
INSERT INTO operations VALUES(1,'01a24260-4871-76c6-ac27-1502a8e1b2b7','01a24260-4868-7013-8acf-dee50e7415bc',1,'u:01a24260-47c5-74c7-9f2e-1f70cec9070e',1796409936188,'{"formatVersion":1,"operationId":"01a24260-4871-76c6-ac27-1502a8e1b2b7","deviceId":"01a24260-4868-7013-8acf-dee50e7415bc","deviceSequence":1,"createdAt":"2026-12-04T18:45:35.985Z","changes":[{"kind":"page.create","pageId":"01a24260-4866-71ad-a261-3fbb5704dc00","parentId":null,"position":"a0","title":"Fixture page"},{"kind":"block.create","blockId":"01a24260-4868-7012-af56-69939f28e699","pageId":"01a24260-4866-71ad-a261-3fbb5704dc00","position":"a0","text":"Fixture block text"}]}');
INSERT INTO operations VALUES(2,'01a24260-49c0-71b8-88d2-c71dca274d0a','01a24260-4868-7013-8acf-dee50e7415bc',2,'u:01a24260-47c5-74c7-9f2e-1f70cec9070e',1796409936341,'{"formatVersion":1,"operationId":"01a24260-49c0-71b8-88d2-c71dca274d0a","deviceId":"01a24260-4868-7013-8acf-dee50e7415bc","deviceSequence":2,"createdAt":"2026-12-04T18:45:36.320Z","changes":[{"kind":"block.textDelta","blockId":"01a24260-4868-7012-af56-69939f28e699","delta":{"seed":1,"inserts":[{"id":{"replica":"01a24260-4868-7013-8acf-dee50e7415bc","clock":0},"originLeft":{"replica":"seed","clock":4294967313},"originRight":null,"text":" (typed)"}],"deletes":[]}}]}');
INSERT INTO operations VALUES(3,'01a24260-49f2-75de-80b0-2b49b84068f6','01a24260-4868-7013-8acf-dee50e7415bc',3,'u:01a24260-47c5-74c7-9f2e-1f70cec9070e',1796409936404,'{"formatVersion":1,"operationId":"01a24260-49f2-75de-80b0-2b49b84068f6","deviceId":"01a24260-4868-7013-8acf-dee50e7415bc","deviceSequence":3,"createdAt":"2026-12-04T18:45:36.370Z","changes":[{"kind":"page.titleDelta","pageId":"01a24260-4866-71ad-a261-3fbb5704dc00","delta":{"seed":1,"inserts":[{"id":{"replica":"01a24260-4868-7013-8acf-dee50e7415bc","clock":0},"originLeft":{"replica":"seed","clock":4294967307},"originRight":null,"text":" (typed)"}],"deletes":[]}}]}');
INSERT INTO operations VALUES(4,'01a24260-4a28-7630-a6ae-6ddf2af96d2e','01a24260-4868-7013-8acf-dee50e7415bc',4,'u:01a24260-47c5-74c7-9f2e-1f70cec9070e',1796409936439,'{"formatVersion":1,"operationId":"01a24260-4a28-7630-a6ae-6ddf2af96d2e","deviceId":"01a24260-4868-7013-8acf-dee50e7415bc","deviceSequence":4,"createdAt":"2026-12-04T18:45:36.424Z","changes":[{"kind":"block.split","blockId":"01a24260-4868-7012-af56-69939f28e699","newBlockId":"01a24260-4a25-7072-88a5-44e54813f25b","position":"a5","after":"seed@4294967313"}]}');
INSERT INTO operations VALUES(5,'01a24260-4a59-7253-be8d-a01a35f8c5c4','01a24260-4868-7013-8acf-dee50e7415bc',5,'u:01a24260-47c5-74c7-9f2e-1f70cec9070e',1796409936496,'{"formatVersion":1,"operationId":"01a24260-4a59-7253-be8d-a01a35f8c5c4","deviceId":"01a24260-4868-7013-8acf-dee50e7415bc","deviceSequence":5,"createdAt":"2026-12-04T18:45:36.473Z","changes":[{"kind":"page.create","pageId":"01a24260-4a51-73a1-9f72-bcf808f1f3ee","parentId":null,"position":"a9","title":"Fixture canvas","layout":"canvas"},{"kind":"block.create","blockId":"01a24260-4a51-73a2-afbd-847ead20ca92","pageId":"01a24260-4a51-73a1-9f72-bcf808f1f3ee","position":"a0","text":"Fixture card"},{"kind":"canvas.set","blockId":"01a24260-4a51-73a2-afbd-847ead20ca92","field":{"type":"placement"},"value":{"at":{"x":40.0,"y":80.0},"color":"amber","kind":"text","z":"a0"}}]}');
CREATE TABLE devices(
            device_id TEXT PRIMARY KEY NOT NULL,
            last_device_sequence INTEGER NOT NULL,
            compacted_device_sequence INTEGER NOT NULL DEFAULT 0, incarnation TEXT, author_id TEXT, principal_key TEXT);
INSERT INTO devices VALUES('01a24260-4868-7013-8acf-dee50e7415bc',5,0,'01a24260-482c-7433-b61d-52c60554b499','u:01a24260-47c5-74c7-9f2e-1f70cec9070e','u:01a24260-47c5-74c7-9f2e-1f70cec9070e');
CREATE TABLE rejected_operations(
            operation_id TEXT PRIMARY KEY NOT NULL,
            device_id TEXT NOT NULL,
            device_sequence INTEGER NOT NULL,
            reason TEXT NOT NULL,
            detail TEXT NOT NULL,
            received_at INTEGER NOT NULL);
CREATE TABLE meta(key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL);
INSERT INTO meta VALUES('schema_version','26');
INSERT INTO meta VALUES('ops_version','26');
INSERT INTO meta VALUES('workspace_id','01a24260-47fa-74d4-8679-bfe711402fd2');
INSERT INTO meta VALUES('server_device_id','01a24260-4825-716a-9b52-0e4acd92e5eb');
INSERT INTO meta VALUES('incarnation','01a24260-482c-7433-b61d-52c60554b499');
CREATE TABLE row_versions(
            entity_kind TEXT NOT NULL,
            entity_id TEXT NOT NULL,
            scope_kind TEXT NOT NULL,
            scope_id TEXT NOT NULL,
            changed_at INTEGER NOT NULL,
            PRIMARY KEY(entity_kind, entity_id));
INSERT INTO row_versions VALUES('page','01a24260-4866-71ad-a261-3fbb5704dc00','page','01a24260-4866-71ad-a261-3fbb5704dc00',3);
INSERT INTO row_versions VALUES('block','01a24260-4868-7012-af56-69939f28e699','page','01a24260-4866-71ad-a261-3fbb5704dc00',4);
INSERT INTO row_versions VALUES('block','01a24260-4a25-7072-88a5-44e54813f25b','page','01a24260-4866-71ad-a261-3fbb5704dc00',4);
INSERT INTO row_versions VALUES('page','01a24260-4a51-73a1-9f72-bcf808f1f3ee','page','01a24260-4a51-73a1-9f72-bcf808f1f3ee',5);
INSERT INTO row_versions VALUES('block','01a24260-4a51-73a2-afbd-847ead20ca92','page','01a24260-4a51-73a1-9f72-bcf808f1f3ee',5);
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
            set_at INTEGER NOT NULL, property_access TEXT, may_add_agents INTEGER NOT NULL DEFAULT 0,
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
INSERT INTO sequence_times VALUES(29940165,1);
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
CREATE TABLE text_moves(
            from_target TEXT NOT NULL,
            replica TEXT NOT NULL,
            clock INTEGER NOT NULL,
            length INTEGER NOT NULL,
            to_target TEXT NOT NULL,
            to_replica TEXT NOT NULL,
            to_seed INTEGER NOT NULL,
            at_sequence INTEGER NOT NULL,
            at_time INTEGER NOT NULL);
INSERT INTO text_moves VALUES('b:01a24260-4868-7012-af56-69939f28e699','01a24260-4868-7013-8acf-dee50e7415bc',0,8,'b:01a24260-4a25-7072-88a5-44e54813f25b','01a24260-4868-7013-8acf-dee50e7415bc',1,4,1796409936439);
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
CREATE INDEX text_moves_from ON text_moves(from_target);
CREATE INDEX text_moves_time ON text_moves(at_time);
CREATE INDEX text_moves_to ON text_moves(to_target);
CREATE INDEX text_moves_id ON text_moves(replica, clock);
COMMIT;
