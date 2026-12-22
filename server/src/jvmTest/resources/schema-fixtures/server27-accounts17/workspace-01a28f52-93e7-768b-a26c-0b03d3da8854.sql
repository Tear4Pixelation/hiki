PRAGMA foreign_keys=OFF;
BEGIN TRANSACTION;
CREATE TABLE pages(
    id TEXT PRIMARY KEY NOT NULL,
    parent_id TEXT,
    position TEXT NOT NULL,
    title TEXT NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0,
    deleted_at TEXT, description_of TEXT, title_version INTEGER NOT NULL DEFAULT 0, title_state TEXT, layout TEXT);
INSERT INTO pages VALUES('01a28f52-9459-70d1-aed5-5c7f98ab4cef',NULL,'a0','Fixture page (typed)',0,NULL,NULL,2,'AQECJDAxYTI4ZjUyLTk0NWEtNzU4Ny1iNWUwLTE3OTc0N2IwNDhjMARzZWVkAgGAgICAEAwARml4dHVyZSBwYWdlAAAIAQGLgICAECAodHlwZWQp',NULL);
INSERT INTO pages VALUES('01a28f52-95fc-71c3-8d32-6ee8cb495231',NULL,'a9','Fixture canvas',0,NULL,NULL,1,NULL,'canvas');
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
INSERT INTO blocks VALUES('01a28f52-945a-7586-ba8c-26d1e4913e69','01a28f52-9459-70d1-aed5-5c7f98ab4cef','a0','Fixture block text',3,0,'01a28f52-945a-7587-b5e0-179747b048c0','AQECJDAxYTI4ZjUyLTk0NWEtNzU4Ny1iNWUwLTE3OTc0N2IwNDhjMARzZWVkAgGAgICAEBIARml4dHVyZSBibG9jayB0ZXh0AAAIBQGRgICAEA==',NULL,NULL);
INSERT INTO blocks VALUES('01a28f52-95de-72bd-b410-7dd9448d62a7','01a28f52-9459-70d1-aed5-5c7f98ab4cef','a5',' (typed)',1,0,'01a28f52-945a-7587-b5e0-179747b048c0','AQEBJDAxYTI4ZjUyLTk0NWEtNzU4Ny1iNWUwLTE3OTc0N2IwNDhjMAEAAAgAICh0eXBlZCk=',NULL,NULL);
INSERT INTO blocks VALUES('01a28f52-95fc-71c4-b6c7-0dd3948f24a2','01a28f52-95fc-71c3-8d32-6ee8cb495231','a0','Fixture card',1,0,'01a28f52-945a-7587-b5e0-179747b048c0',NULL,NULL,'{"at":{"x":40.0,"y":80.0},"color":"amber","kind":"text","z":"a0"}');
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
INSERT INTO page_iterations VALUES('01a28f52-9626-7197-8bf2-0536cfd8eb41','01a28f52-9459-70d1-aed5-5c7f98ab4cef',1797700884027,'{"id":"01a28f52-9626-7197-8bf2-0536cfd8eb41","pageId":"01a28f52-9459-70d1-aed5-5c7f98ab4cef","kind":"manual","message":"Fixture iteration","author":{"type":"user","userId":"01a28f52-93b7-72b3-8589-57fb9224e7dc"},"createdAt":1797700884027,"atSequence":6,"capturedAt":1797700884027,"manifestHash":"9ee65130b464e970b7cbd8d7046bf25bd3e4b6de65b4b715aff48abde3e77a90","byteSize":403,"uniqueBytes":395,"added":2,"deleted":false}',0);
CREATE TABLE operations(
            server_sequence INTEGER PRIMARY KEY NOT NULL,
            operation_id TEXT NOT NULL UNIQUE,
            device_id TEXT NOT NULL,
            device_sequence INTEGER NOT NULL,
            author_id TEXT,
            received_at INTEGER NOT NULL,
            operation_json TEXT NOT NULL);
INSERT INTO operations VALUES(1,'01a28f52-9460-74bd-8a89-a86974636695','01a28f52-945a-7587-b5e0-179747b048c0',1,'u:01a28f52-93b7-72b3-8589-57fb9224e7dc',1797700883729,'{"formatVersion":1,"operationId":"01a28f52-9460-74bd-8a89-a86974636695","deviceId":"01a28f52-945a-7587-b5e0-179747b048c0","deviceSequence":1,"createdAt":"2026-12-19T17:21:23.552Z","changes":[{"kind":"page.create","pageId":"01a28f52-9459-70d1-aed5-5c7f98ab4cef","parentId":null,"position":"a0","title":"Fixture page"},{"kind":"block.create","blockId":"01a28f52-945a-7586-ba8c-26d1e4913e69","pageId":"01a28f52-9459-70d1-aed5-5c7f98ab4cef","position":"a0","text":"Fixture block text"}]}');
INSERT INTO operations VALUES(2,'01a28f52-959e-7099-9d3d-dffabc50c922','01a28f52-945a-7587-b5e0-179747b048c0',2,'u:01a28f52-93b7-72b3-8589-57fb9224e7dc',1797700883890,'{"formatVersion":1,"operationId":"01a28f52-959e-7099-9d3d-dffabc50c922","deviceId":"01a28f52-945a-7587-b5e0-179747b048c0","deviceSequence":2,"createdAt":"2026-12-19T17:21:23.870Z","changes":[{"kind":"block.textDelta","blockId":"01a28f52-945a-7586-ba8c-26d1e4913e69","delta":{"seed":1,"inserts":[{"id":{"replica":"01a28f52-945a-7587-b5e0-179747b048c0","clock":0},"originLeft":{"replica":"seed","clock":4294967313},"originRight":null,"text":" (typed)"}],"deletes":[]}}]}');
INSERT INTO operations VALUES(3,'01a28f52-95c7-73a1-9629-7edc0aa15671','01a28f52-945a-7587-b5e0-179747b048c0',3,'u:01a28f52-93b7-72b3-8589-57fb9224e7dc',1797700883925,'{"formatVersion":1,"operationId":"01a28f52-95c7-73a1-9629-7edc0aa15671","deviceId":"01a28f52-945a-7587-b5e0-179747b048c0","deviceSequence":3,"createdAt":"2026-12-19T17:21:23.911Z","changes":[{"kind":"page.titleDelta","pageId":"01a28f52-9459-70d1-aed5-5c7f98ab4cef","delta":{"seed":1,"inserts":[{"id":{"replica":"01a28f52-945a-7587-b5e0-179747b048c0","clock":0},"originLeft":{"replica":"seed","clock":4294967307},"originRight":null,"text":" (typed)"}],"deletes":[]}}]}');
INSERT INTO operations VALUES(4,'01a28f52-95e1-75dc-b0bd-da3d09757127','01a28f52-945a-7587-b5e0-179747b048c0',4,'u:01a28f52-93b7-72b3-8589-57fb9224e7dc',1797700883948,'{"formatVersion":1,"operationId":"01a28f52-95e1-75dc-b0bd-da3d09757127","deviceId":"01a28f52-945a-7587-b5e0-179747b048c0","deviceSequence":4,"createdAt":"2026-12-19T17:21:23.937Z","changes":[{"kind":"block.split","blockId":"01a28f52-945a-7586-ba8c-26d1e4913e69","newBlockId":"01a28f52-95de-72bd-b410-7dd9448d62a7","position":"a5","after":"seed@4294967313"}]}');
INSERT INTO operations VALUES(5,'01a28f52-9604-754e-93e4-1aacb58a57f5','01a28f52-945a-7587-b5e0-179747b048c0',5,'u:01a28f52-93b7-72b3-8589-57fb9224e7dc',1797700883989,'{"formatVersion":1,"operationId":"01a28f52-9604-754e-93e4-1aacb58a57f5","deviceId":"01a28f52-945a-7587-b5e0-179747b048c0","deviceSequence":5,"createdAt":"2026-12-19T17:21:23.972Z","changes":[{"kind":"page.create","pageId":"01a28f52-95fc-71c3-8d32-6ee8cb495231","parentId":null,"position":"a9","title":"Fixture canvas","layout":"canvas"},{"kind":"block.create","blockId":"01a28f52-95fc-71c4-b6c7-0dd3948f24a2","pageId":"01a28f52-95fc-71c3-8d32-6ee8cb495231","position":"a0","text":"Fixture card"},{"kind":"canvas.set","blockId":"01a28f52-95fc-71c4-b6c7-0dd3948f24a2","field":{"type":"placement"},"value":{"at":{"x":40.0,"y":80.0},"color":"amber","kind":"text","z":"a0"}}]}');
INSERT INTO operations VALUES(6,'01a28f52-962d-779c-a722-9ef25a1552c7','01a28f52-945a-7587-b5e0-179747b048c0',6,'u:01a28f52-93b7-72b3-8589-57fb9224e7dc',1797700884027,'{"formatVersion":1,"operationId":"01a28f52-962d-779c-a722-9ef25a1552c7","deviceId":"01a28f52-945a-7587-b5e0-179747b048c0","deviceSequence":6,"createdAt":"2026-12-19T17:21:24.013Z","changes":[{"kind":"page.saveIteration","pageId":"01a28f52-9459-70d1-aed5-5c7f98ab4cef","iterationId":"01a28f52-9626-7197-8bf2-0536cfd8eb41","message":"Fixture iteration","author":{"type":"user","userId":"01a28f52-93b7-72b3-8589-57fb9224e7dc"},"iterationKind":"manual"}]}');
CREATE TABLE devices(
            device_id TEXT PRIMARY KEY NOT NULL,
            last_device_sequence INTEGER NOT NULL,
            compacted_device_sequence INTEGER NOT NULL DEFAULT 0, incarnation TEXT, author_id TEXT, principal_key TEXT);
INSERT INTO devices VALUES('01a28f52-945a-7587-b5e0-179747b048c0',6,0,'01a28f52-9422-7071-a3cd-f31c316299c4','u:01a28f52-93b7-72b3-8589-57fb9224e7dc','u:01a28f52-93b7-72b3-8589-57fb9224e7dc');
CREATE TABLE rejected_operations(
            operation_id TEXT PRIMARY KEY NOT NULL,
            device_id TEXT NOT NULL,
            device_sequence INTEGER NOT NULL,
            reason TEXT NOT NULL,
            detail TEXT NOT NULL,
            received_at INTEGER NOT NULL);
CREATE TABLE meta(key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL);
INSERT INTO meta VALUES('schema_version','27');
INSERT INTO meta VALUES('ops_version','27');
INSERT INTO meta VALUES('workspace_id','01a28f52-93e7-768b-a26c-0b03d3da8854');
INSERT INTO meta VALUES('server_device_id','01a28f52-941a-705e-9add-e863837e05e6');
INSERT INTO meta VALUES('incarnation','01a28f52-9422-7071-a3cd-f31c316299c4');
CREATE TABLE row_versions(
            entity_kind TEXT NOT NULL,
            entity_id TEXT NOT NULL,
            scope_kind TEXT NOT NULL,
            scope_id TEXT NOT NULL,
            changed_at INTEGER NOT NULL,
            PRIMARY KEY(entity_kind, entity_id));
INSERT INTO row_versions VALUES('page','01a28f52-9459-70d1-aed5-5c7f98ab4cef','page','01a28f52-9459-70d1-aed5-5c7f98ab4cef',3);
INSERT INTO row_versions VALUES('block','01a28f52-945a-7586-ba8c-26d1e4913e69','page','01a28f52-9459-70d1-aed5-5c7f98ab4cef',4);
INSERT INTO row_versions VALUES('block','01a28f52-95de-72bd-b410-7dd9448d62a7','page','01a28f52-9459-70d1-aed5-5c7f98ab4cef',4);
INSERT INTO row_versions VALUES('page','01a28f52-95fc-71c3-8d32-6ee8cb495231','page','01a28f52-95fc-71c3-8d32-6ee8cb495231',5);
INSERT INTO row_versions VALUES('block','01a28f52-95fc-71c4-b6c7-0dd3948f24a2','page','01a28f52-95fc-71c3-8d32-6ee8cb495231',5);
INSERT INTO row_versions VALUES('pageIteration','01a28f52-9626-7197-8bf2-0536cfd8eb41','page','01a28f52-9459-70d1-aed5-5c7f98ab4cef',6);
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
INSERT INTO sequence_times VALUES(29961681,1);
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
INSERT INTO text_moves VALUES('b:01a28f52-945a-7586-ba8c-26d1e4913e69','01a28f52-945a-7587-b5e0-179747b048c0',0,8,'b:01a28f52-95de-72bd-b410-7dd9448d62a7','01a28f52-945a-7587-b5e0-179747b048c0',1,4,1797700883948);
CREATE TABLE iteration_objects(
            hash TEXT PRIMARY KEY NOT NULL,
            bytes BLOB NOT NULL,
            size INTEGER NOT NULL,
            ref_count INTEGER NOT NULL);
INSERT INTO iteration_objects VALUES('f2282843e5817c732650bc596649fe5956e79d3414af872ce222452f14646f7b',x'7b226964223a2230316132386635322d393435612d373538362d626138632d323664316534393133653639222c2274657874223a224669787475726520626c6f636b2074657874227d',73,1);
INSERT INTO iteration_objects VALUES('6bc1c732db3a672ae1fd70a1a36658cb6eeaedf0503540f38bc79e7d0e99376d',x'7b226964223a2230316132386635322d393564652d373262642d623431302d376464393434386436326137222c2274657874223a222028747970656429227d',63,1);
INSERT INTO iteration_objects VALUES('9ee65130b464e970b7cbd8d7046bf25bd3e4b6de65b4b715aff48abde3e77a90',x'00ab562a484c4ff54c51b25232304c34b2483335d2b53431b5d435374831d44d4c4d31d5354d364fb3b4484c32494e4d53d2512ac92cc949052a77cbac28292d4a5500e957d028a92c484dd1044a27e5e42767172b59452ba519195918599818a79a5a189a279b1b1b99991a24259b5a9a999958a6a59a5a9a9aa59a5ba6189b189a24a659981b25a71a191999981aa5199a989998a59927010d334b4a3604e94c49324e3433374a4c354c4b313748344c34363333b5484e324b4d053a31cdc0d4c0d8d4c420cdd82229d9dc32d53cc520d5d2d2d8dc2c4529564729b12438b5b034352f19e868331da5e4c40290b3531c4b94ac0ccd2dcdcd0d0c2c2c4c0c8ccc6b01',259,1);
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
