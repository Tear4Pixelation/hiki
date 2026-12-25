PRAGMA foreign_keys=OFF;
BEGIN TRANSACTION;
CREATE TABLE pages(
    id TEXT PRIMARY KEY NOT NULL,
    parent_id TEXT,
    position TEXT NOT NULL,
    title TEXT NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0,
    deleted_at TEXT, description_of TEXT, title_version INTEGER NOT NULL DEFAULT 0, title_state TEXT, layout TEXT);
INSERT INTO pages VALUES('01a2a810-6980-75da-be95-0f4620608234',NULL,'a0','Fixture page (typed)',0,NULL,NULL,2,'AQECJDAxYTJhODEwLTY5ODAtNzVkYy04YjljLWNmZThkNDI1ZjFiMwRzZWVkAgGAgICAEAwARml4dHVyZSBwYWdlAAAIAQGLgICAECAodHlwZWQp',NULL);
INSERT INTO pages VALUES('01a2a810-6b19-72c0-a46c-c588099f80f7',NULL,'a9','Fixture canvas',0,NULL,NULL,1,NULL,'canvas');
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
INSERT INTO blocks VALUES('01a2a810-6980-75db-b1f1-73badeb3b1c9','01a2a810-6980-75da-be95-0f4620608234','a0','Fixture block text',3,0,'01a2a810-6980-75dc-8b9c-cfe8d425f1b3','AQECJDAxYTJhODEwLTY5ODAtNzVkYy04YjljLWNmZThkNDI1ZjFiMwRzZWVkAgGAgICAEBIARml4dHVyZSBibG9jayB0ZXh0AAAIBQGRgICAEA==',NULL,NULL);
INSERT INTO blocks VALUES('01a2a810-6af0-71f4-a048-7dec9ef01a66','01a2a810-6980-75da-be95-0f4620608234','a5',' (typed)',1,0,'01a2a810-6980-75dc-8b9c-cfe8d425f1b3','AQEBJDAxYTJhODEwLTY5ODAtNzVkYy04YjljLWNmZThkNDI1ZjFiMwEAAAgAICh0eXBlZCk=',NULL,NULL);
INSERT INTO blocks VALUES('01a2a810-6b19-72c1-a6a5-799c563fa4ff','01a2a810-6b19-72c0-a46c-c588099f80f7','a0','Fixture card',1,0,'01a2a810-6980-75dc-8b9c-cfe8d425f1b3',NULL,NULL,'{"at":{"x":40.0,"y":80.0},"color":"amber","kind":"text","z":"a0"}');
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
CREATE TABLE page_iterations(
    id TEXT PRIMARY KEY NOT NULL,
    page_id TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    data TEXT NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0);
INSERT INTO page_iterations VALUES('01a2a810-6b54-76d0-ad4c-15cb56ca3c58','01a2a810-6980-75da-be95-0f4620608234',1798115978092,'{"id":"01a2a810-6b54-76d0-ad4c-15cb56ca3c58","pageId":"01a2a810-6980-75da-be95-0f4620608234","kind":"manual","message":"Fixture iteration","author":{"type":"user","userId":"01a2a810-68ed-746e-93fe-19963d67ca3d"},"createdAt":1798115978092,"atSequence":6,"capturedAt":1798115978092,"manifestHash":"17cc06cdb67355a6deb2cd09797555e7297cbdd5655d8ed9eb011280cf480ae3","byteSize":403,"uniqueBytes":396,"added":2,"deleted":false}',0);
CREATE TABLE operations(
            server_sequence INTEGER PRIMARY KEY NOT NULL,
            operation_id TEXT NOT NULL UNIQUE,
            device_id TEXT NOT NULL,
            device_sequence INTEGER NOT NULL,
            author_id TEXT,
            received_at INTEGER NOT NULL,
            operation_json TEXT NOT NULL);
INSERT INTO operations VALUES(1,'01a2a810-6985-722a-aab1-e66923090350','01a2a810-6980-75dc-8b9c-cfe8d425f1b3',1,'u:01a2a810-68ed-746e-93fe-19963d67ca3d',1798115977787,'{"formatVersion":1,"operationId":"01a2a810-6985-722a-aab1-e66923090350","deviceId":"01a2a810-6980-75dc-8b9c-cfe8d425f1b3","deviceSequence":1,"createdAt":"2026-12-24T12:39:37.605Z","changes":[{"kind":"page.create","pageId":"01a2a810-6980-75da-be95-0f4620608234","parentId":null,"position":"a0","title":"Fixture page"},{"kind":"block.create","blockId":"01a2a810-6980-75db-b1f1-73badeb3b1c9","pageId":"01a2a810-6980-75da-be95-0f4620608234","position":"a0","text":"Fixture block text"}]}');
INSERT INTO operations VALUES(2,'01a2a810-6ab7-741d-8c02-2f573af527b3','01a2a810-6980-75dc-8b9c-cfe8d425f1b3',2,'u:01a2a810-68ed-746e-93fe-19963d67ca3d',1798115977926,'{"formatVersion":1,"operationId":"01a2a810-6ab7-741d-8c02-2f573af527b3","deviceId":"01a2a810-6980-75dc-8b9c-cfe8d425f1b3","deviceSequence":2,"createdAt":"2026-12-24T12:39:37.911Z","changes":[{"kind":"block.textDelta","blockId":"01a2a810-6980-75db-b1f1-73badeb3b1c9","delta":{"seed":1,"inserts":[{"id":{"replica":"01a2a810-6980-75dc-8b9c-cfe8d425f1b3","clock":0},"originLeft":{"replica":"seed","clock":4294967313},"originRight":null,"text":" (typed)"}],"deletes":[]}}]}');
INSERT INTO operations VALUES(3,'01a2a810-6adb-740d-bcdb-71c71f4b9bae','01a2a810-6980-75dc-8b9c-cfe8d425f1b3',3,'u:01a2a810-68ed-746e-93fe-19963d67ca3d',1798115977958,'{"formatVersion":1,"operationId":"01a2a810-6adb-740d-bcdb-71c71f4b9bae","deviceId":"01a2a810-6980-75dc-8b9c-cfe8d425f1b3","deviceSequence":3,"createdAt":"2026-12-24T12:39:37.947Z","changes":[{"kind":"page.titleDelta","pageId":"01a2a810-6980-75da-be95-0f4620608234","delta":{"seed":1,"inserts":[{"id":{"replica":"01a2a810-6980-75dc-8b9c-cfe8d425f1b3","clock":0},"originLeft":{"replica":"seed","clock":4294967307},"originRight":null,"text":" (typed)"}],"deletes":[]}}]}');
INSERT INTO operations VALUES(4,'01a2a810-6af2-70cc-8fd7-278665d4460a','01a2a810-6980-75dc-8b9c-cfe8d425f1b3',4,'u:01a2a810-68ed-746e-93fe-19963d67ca3d',1798115977986,'{"formatVersion":1,"operationId":"01a2a810-6af2-70cc-8fd7-278665d4460a","deviceId":"01a2a810-6980-75dc-8b9c-cfe8d425f1b3","deviceSequence":4,"createdAt":"2026-12-24T12:39:37.970Z","changes":[{"kind":"block.split","blockId":"01a2a810-6980-75db-b1f1-73badeb3b1c9","newBlockId":"01a2a810-6af0-71f4-a048-7dec9ef01a66","position":"a5","after":"seed@4294967313"}]}');
INSERT INTO operations VALUES(5,'01a2a810-6b22-76e2-9e1b-75372f15df42','01a2a810-6980-75dc-8b9c-cfe8d425f1b3',5,'u:01a2a810-68ed-746e-93fe-19963d67ca3d',1798115978051,'{"formatVersion":1,"operationId":"01a2a810-6b22-76e2-9e1b-75372f15df42","deviceId":"01a2a810-6980-75dc-8b9c-cfe8d425f1b3","deviceSequence":5,"createdAt":"2026-12-24T12:39:38.018Z","changes":[{"kind":"page.create","pageId":"01a2a810-6b19-72c0-a46c-c588099f80f7","parentId":null,"position":"a9","title":"Fixture canvas","layout":"canvas"},{"kind":"block.create","blockId":"01a2a810-6b19-72c1-a6a5-799c563fa4ff","pageId":"01a2a810-6b19-72c0-a46c-c588099f80f7","position":"a0","text":"Fixture card"},{"kind":"canvas.set","blockId":"01a2a810-6b19-72c1-a6a5-799c563fa4ff","field":{"type":"placement"},"value":{"at":{"x":40.0,"y":80.0},"color":"amber","kind":"text","z":"a0"}}]}');
INSERT INTO operations VALUES(6,'01a2a810-6b5c-7249-9ca9-c34cdc01300f','01a2a810-6980-75dc-8b9c-cfe8d425f1b3',6,'u:01a2a810-68ed-746e-93fe-19963d67ca3d',1798115978092,'{"formatVersion":1,"operationId":"01a2a810-6b5c-7249-9ca9-c34cdc01300f","deviceId":"01a2a810-6980-75dc-8b9c-cfe8d425f1b3","deviceSequence":6,"createdAt":"2026-12-24T12:39:38.076Z","changes":[{"kind":"page.saveIteration","pageId":"01a2a810-6980-75da-be95-0f4620608234","iterationId":"01a2a810-6b54-76d0-ad4c-15cb56ca3c58","message":"Fixture iteration","author":{"type":"user","userId":"01a2a810-68ed-746e-93fe-19963d67ca3d"},"iterationKind":"manual"}]}');
CREATE TABLE devices(
            device_id TEXT PRIMARY KEY NOT NULL,
            last_device_sequence INTEGER NOT NULL,
            compacted_device_sequence INTEGER NOT NULL DEFAULT 0, incarnation TEXT, author_id TEXT, principal_key TEXT);
INSERT INTO devices VALUES('01a2a810-6980-75dc-8b9c-cfe8d425f1b3',6,0,'01a2a810-694e-7674-9aaa-d20c7670a2f7','u:01a2a810-68ed-746e-93fe-19963d67ca3d','u:01a2a810-68ed-746e-93fe-19963d67ca3d');
CREATE TABLE rejected_operations(
            operation_id TEXT PRIMARY KEY NOT NULL,
            device_id TEXT NOT NULL,
            device_sequence INTEGER NOT NULL,
            reason TEXT NOT NULL,
            detail TEXT NOT NULL,
            received_at INTEGER NOT NULL);
CREATE TABLE meta(key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL);
INSERT INTO meta VALUES('schema_version','28');
INSERT INTO meta VALUES('ops_version','27');
INSERT INTO meta VALUES('workspace_id','01a2a810-6915-7529-918c-b1eda58152e9');
INSERT INTO meta VALUES('server_device_id','01a2a810-6948-709a-a5c7-f9ed1048561a');
INSERT INTO meta VALUES('incarnation','01a2a810-694e-7674-9aaa-d20c7670a2f7');
CREATE TABLE row_versions(
            entity_kind TEXT NOT NULL,
            entity_id TEXT NOT NULL,
            scope_kind TEXT NOT NULL,
            scope_id TEXT NOT NULL,
            changed_at INTEGER NOT NULL,
            PRIMARY KEY(entity_kind, entity_id));
INSERT INTO row_versions VALUES('page','01a2a810-6980-75da-be95-0f4620608234','page','01a2a810-6980-75da-be95-0f4620608234',3);
INSERT INTO row_versions VALUES('block','01a2a810-6980-75db-b1f1-73badeb3b1c9','page','01a2a810-6980-75da-be95-0f4620608234',4);
INSERT INTO row_versions VALUES('block','01a2a810-6af0-71f4-a048-7dec9ef01a66','page','01a2a810-6980-75da-be95-0f4620608234',4);
INSERT INTO row_versions VALUES('page','01a2a810-6b19-72c0-a46c-c588099f80f7','page','01a2a810-6b19-72c0-a46c-c588099f80f7',5);
INSERT INTO row_versions VALUES('block','01a2a810-6b19-72c1-a6a5-799c563fa4ff','page','01a2a810-6b19-72c0-a46c-c588099f80f7',5);
INSERT INTO row_versions VALUES('pageIteration','01a2a810-6b54-76d0-ad4c-15cb56ca3c58','page','01a2a810-6980-75da-be95-0f4620608234',6);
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
INSERT INTO file_blobs VALUES('87078e3b72010a4ff4af6ff38932ef5034846df4aecd377cf1fe866d96cc3fb9',x'466978747572652066696c65',12);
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
            unreferenced_since INTEGER, name TEXT NOT NULL DEFAULT '', home_page_id TEXT, on_files INTEGER NOT NULL DEFAULT 0, kept_until INTEGER, deleted_at INTEGER);
INSERT INTO files VALUES('fbcf8d1acef92867245cba90780d3aed','ready','87078e3b72010a4ff4af6ff38932ef5034846df4aecd377cf1fe866d96cc3fb9','7f31930ca99d4df486592a3961fe13af','application/octet-stream',0,0,0,12,'u:01a2a810-68ed-746e-93fe-19963d67ca3d',1794823200000,0,NULL,'fixture.txt',NULL,1,NULL,NULL);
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
INSERT INTO sequence_times VALUES(29968599,1);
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
INSERT INTO text_moves VALUES('b:01a2a810-6980-75db-b1f1-73badeb3b1c9','01a2a810-6980-75dc-8b9c-cfe8d425f1b3',0,8,'b:01a2a810-6af0-71f4-a048-7dec9ef01a66','01a2a810-6980-75dc-8b9c-cfe8d425f1b3',1,4,1798115977986);
CREATE TABLE iteration_objects(
            hash TEXT PRIMARY KEY NOT NULL,
            bytes BLOB NOT NULL,
            size INTEGER NOT NULL,
            ref_count INTEGER NOT NULL);
INSERT INTO iteration_objects VALUES('002e155f7832f051412e1f1bb8350efcfc253babfbe4d5168f3ef1a3ec453f2c',x'7b226964223a2230316132613831302d363938302d373564622d623166312d373362616465623362316339222c2274657874223a224669787475726520626c6f636b2074657874227d',73,1);
INSERT INTO iteration_objects VALUES('0560f2f2c06c74bd47c16affc4267065ab81ad0546b271713214239d7b0beb6a',x'7b226964223a2230316132613831302d366166302d373166342d613034382d376465633965663031613636222c2274657874223a222028747970656429227d',63,1);
INSERT INTO iteration_objects VALUES('17cc06cdb67355a6deb2cd09797555e7297cbdd5655d8ed9eb011280cf480ae3',x'00ab562a484c4ff54c51b25232304c344ab43034d035b3b430d035374d49d44d4ab534d53548333133323033b030323651d2512ac92cc949052a77cbac28292d4a5500e957d028a92c484dd1044a27e5e42767172b59452b191818a51a9a9aa6995b181ba519981a9a1802f96986494916c6a606a969c969c946a6c64989496949a92629a686661669c6a9698689c6a9c926a6c66946c940c30c4ccd0cd28c806c03b3647393a41413f36443b3c4b4b464132333730333d3c4240bc3c414035313b3242373437343632343132363cb14f32483a4d424b344a5581da5c492e0d4c2d2d4bc64a0a3cd749492130b40ce4e712c51b23234b7b4303434b534b730b034aa0500',260,1);
CREATE TABLE iteration_files(
            iteration_id TEXT NOT NULL,
            file_id TEXT NOT NULL,
            PRIMARY KEY(iteration_id, file_id));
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
CREATE INDEX page_iterations_by_page ON page_iterations(page_id, created_at);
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
CREATE INDEX iteration_files_by_file ON iteration_files(file_id);
COMMIT;
