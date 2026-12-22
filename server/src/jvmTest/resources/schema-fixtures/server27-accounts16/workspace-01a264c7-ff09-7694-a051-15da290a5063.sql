PRAGMA foreign_keys=OFF;
BEGIN TRANSACTION;
CREATE TABLE pages(
    id TEXT PRIMARY KEY NOT NULL,
    parent_id TEXT,
    position TEXT NOT NULL,
    title TEXT NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0,
    deleted_at TEXT, description_of TEXT, title_version INTEGER NOT NULL DEFAULT 0, title_state TEXT, layout TEXT);
INSERT INTO pages VALUES('01a264c7-ff72-75fe-bec0-733fe708f1aa',NULL,'a0','Fixture page (typed)',0,NULL,NULL,2,'AQECJDAxYTI2NGM3LWZmNzItNzYwMC1iYTI3LTRkZjBjM2VlM2IwYgRzZWVkAgGAgICAEAwARml4dHVyZSBwYWdlAAAIAQGLgICAECAodHlwZWQp',NULL);
INSERT INTO pages VALUES('01a264c8-00f4-75c1-a137-a7edfd8d90fb',NULL,'a9','Fixture canvas',0,NULL,NULL,1,NULL,'canvas');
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
INSERT INTO blocks VALUES('01a264c7-ff72-75ff-822f-f4488ddff214','01a264c7-ff72-75fe-bec0-733fe708f1aa','a0','Fixture block text',3,0,'01a264c7-ff72-7600-ba27-4df0c3ee3b0b','AQECJDAxYTI2NGM3LWZmNzItNzYwMC1iYTI3LTRkZjBjM2VlM2IwYgRzZWVkAgGAgICAEBIARml4dHVyZSBibG9jayB0ZXh0AAAIBQGRgICAEA==',NULL,NULL);
INSERT INTO blocks VALUES('01a264c8-00d5-751f-9f5a-965a83cd7aed','01a264c7-ff72-75fe-bec0-733fe708f1aa','a5',' (typed)',1,0,'01a264c7-ff72-7600-ba27-4df0c3ee3b0b','AQEBJDAxYTI2NGM3LWZmNzItNzYwMC1iYTI3LTRkZjBjM2VlM2IwYgEAAAgAICh0eXBlZCk=',NULL,NULL);
INSERT INTO blocks VALUES('01a264c8-00f4-75c2-aed3-c43a9b2166b1','01a264c8-00f4-75c1-a137-a7edfd8d90fb','a0','Fixture card',1,0,'01a264c7-ff72-7600-ba27-4df0c3ee3b0b',NULL,NULL,'{"at":{"x":40.0,"y":80.0},"color":"amber","kind":"text","z":"a0"}');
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
INSERT INTO page_iterations VALUES('01a264c8-011f-736a-9a41-76a14807f3d3','01a264c7-ff72-75fe-bec0-733fe708f1aa',1796987158836,'{"id":"01a264c8-011f-736a-9a41-76a14807f3d3","pageId":"01a264c7-ff72-75fe-bec0-733fe708f1aa","kind":"manual","message":"Fixture iteration","author":{"type":"user","userId":"01a264c7-fedd-7247-b90c-7dab58452247"},"createdAt":1796987158836,"atSequence":6,"capturedAt":1796987158836,"manifestHash":"644516f373e71594b1ff674dd0cbe6133c2418d89d199957b66e3f86de11514c","byteSize":403,"uniqueBytes":403,"added":2,"deleted":false}',0);
CREATE TABLE operations(
            server_sequence INTEGER PRIMARY KEY NOT NULL,
            operation_id TEXT NOT NULL UNIQUE,
            device_id TEXT NOT NULL,
            device_sequence INTEGER NOT NULL,
            author_id TEXT,
            received_at INTEGER NOT NULL,
            operation_json TEXT NOT NULL);
INSERT INTO operations VALUES(1,'01a264c7-ff78-77fb-a71f-51511c12b0cc','01a264c7-ff72-7600-ba27-4df0c3ee3b0b',1,'u:01a264c7-fedd-7247-b90c-7dab58452247',1796987158567,'{"formatVersion":1,"operationId":"01a264c7-ff78-77fb-a71f-51511c12b0cc","deviceId":"01a264c7-ff72-7600-ba27-4df0c3ee3b0b","deviceSequence":1,"createdAt":"2026-12-11T11:05:58.392Z","changes":[{"kind":"page.create","pageId":"01a264c7-ff72-75fe-bec0-733fe708f1aa","parentId":null,"position":"a0","title":"Fixture page"},{"kind":"block.create","blockId":"01a264c7-ff72-75ff-822f-f4488ddff214","pageId":"01a264c7-ff72-75fe-bec0-733fe708f1aa","position":"a0","text":"Fixture block text"}]}');
INSERT INTO operations VALUES(2,'01a264c8-009a-70c2-afa9-c8301ebe4384','01a264c7-ff72-7600-ba27-4df0c3ee3b0b',2,'u:01a264c7-fedd-7247-b90c-7dab58452247',1796987158698,'{"formatVersion":1,"operationId":"01a264c8-009a-70c2-afa9-c8301ebe4384","deviceId":"01a264c7-ff72-7600-ba27-4df0c3ee3b0b","deviceSequence":2,"createdAt":"2026-12-11T11:05:58.682Z","changes":[{"kind":"block.textDelta","blockId":"01a264c7-ff72-75ff-822f-f4488ddff214","delta":{"seed":1,"inserts":[{"id":{"replica":"01a264c7-ff72-7600-ba27-4df0c3ee3b0b","clock":0},"originLeft":{"replica":"seed","clock":4294967313},"originRight":null,"text":" (typed)"}],"deletes":[]}}]}');
INSERT INTO operations VALUES(3,'01a264c8-00c0-7024-8e10-f59cb78c0589','01a264c7-ff72-7600-ba27-4df0c3ee3b0b',3,'u:01a264c7-fedd-7247-b90c-7dab58452247',1796987158731,'{"formatVersion":1,"operationId":"01a264c8-00c0-7024-8e10-f59cb78c0589","deviceId":"01a264c7-ff72-7600-ba27-4df0c3ee3b0b","deviceSequence":3,"createdAt":"2026-12-11T11:05:58.720Z","changes":[{"kind":"page.titleDelta","pageId":"01a264c7-ff72-75fe-bec0-733fe708f1aa","delta":{"seed":1,"inserts":[{"id":{"replica":"01a264c7-ff72-7600-ba27-4df0c3ee3b0b","clock":0},"originLeft":{"replica":"seed","clock":4294967307},"originRight":null,"text":" (typed)"}],"deletes":[]}}]}');
INSERT INTO operations VALUES(4,'01a264c8-00d8-74a8-9fb5-0df87e5a0a1c','01a264c7-ff72-7600-ba27-4df0c3ee3b0b',4,'u:01a264c7-fedd-7247-b90c-7dab58452247',1796987158756,'{"formatVersion":1,"operationId":"01a264c8-00d8-74a8-9fb5-0df87e5a0a1c","deviceId":"01a264c7-ff72-7600-ba27-4df0c3ee3b0b","deviceSequence":4,"createdAt":"2026-12-11T11:05:58.744Z","changes":[{"kind":"block.split","blockId":"01a264c7-ff72-75ff-822f-f4488ddff214","newBlockId":"01a264c8-00d5-751f-9f5a-965a83cd7aed","position":"a5","after":"seed@4294967313"}]}');
INSERT INTO operations VALUES(5,'01a264c8-00fd-723b-85d3-c58ce774e10e','01a264c7-ff72-7600-ba27-4df0c3ee3b0b',5,'u:01a264c7-fedd-7247-b90c-7dab58452247',1796987158798,'{"formatVersion":1,"operationId":"01a264c8-00fd-723b-85d3-c58ce774e10e","deviceId":"01a264c7-ff72-7600-ba27-4df0c3ee3b0b","deviceSequence":5,"createdAt":"2026-12-11T11:05:58.781Z","changes":[{"kind":"page.create","pageId":"01a264c8-00f4-75c1-a137-a7edfd8d90fb","parentId":null,"position":"a9","title":"Fixture canvas","layout":"canvas"},{"kind":"block.create","blockId":"01a264c8-00f4-75c2-aed3-c43a9b2166b1","pageId":"01a264c8-00f4-75c1-a137-a7edfd8d90fb","position":"a0","text":"Fixture card"},{"kind":"canvas.set","blockId":"01a264c8-00f4-75c2-aed3-c43a9b2166b1","field":{"type":"placement"},"value":{"at":{"x":40.0,"y":80.0},"color":"amber","kind":"text","z":"a0"}}]}');
INSERT INTO operations VALUES(6,'01a264c8-0125-7058-989c-9ddd5c21126a','01a264c7-ff72-7600-ba27-4df0c3ee3b0b',6,'u:01a264c7-fedd-7247-b90c-7dab58452247',1796987158836,'{"formatVersion":1,"operationId":"01a264c8-0125-7058-989c-9ddd5c21126a","deviceId":"01a264c7-ff72-7600-ba27-4df0c3ee3b0b","deviceSequence":6,"createdAt":"2026-12-11T11:05:58.821Z","changes":[{"kind":"page.saveIteration","pageId":"01a264c7-ff72-75fe-bec0-733fe708f1aa","iterationId":"01a264c8-011f-736a-9a41-76a14807f3d3","message":"Fixture iteration","author":{"type":"user","userId":"01a264c7-fedd-7247-b90c-7dab58452247"},"iterationKind":"manual"}]}');
CREATE TABLE devices(
            device_id TEXT PRIMARY KEY NOT NULL,
            last_device_sequence INTEGER NOT NULL,
            compacted_device_sequence INTEGER NOT NULL DEFAULT 0, incarnation TEXT, author_id TEXT, principal_key TEXT);
INSERT INTO devices VALUES('01a264c7-ff72-7600-ba27-4df0c3ee3b0b',6,0,'01a264c7-ff3f-74d2-acd1-d0d732e52600','u:01a264c7-fedd-7247-b90c-7dab58452247','u:01a264c7-fedd-7247-b90c-7dab58452247');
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
INSERT INTO meta VALUES('workspace_id','01a264c7-ff09-7694-a051-15da290a5063');
INSERT INTO meta VALUES('server_device_id','01a264c7-ff38-7585-bc1e-aca75f3d434d');
INSERT INTO meta VALUES('incarnation','01a264c7-ff3f-74d2-acd1-d0d732e52600');
CREATE TABLE row_versions(
            entity_kind TEXT NOT NULL,
            entity_id TEXT NOT NULL,
            scope_kind TEXT NOT NULL,
            scope_id TEXT NOT NULL,
            changed_at INTEGER NOT NULL,
            PRIMARY KEY(entity_kind, entity_id));
INSERT INTO row_versions VALUES('page','01a264c7-ff72-75fe-bec0-733fe708f1aa','page','01a264c7-ff72-75fe-bec0-733fe708f1aa',3);
INSERT INTO row_versions VALUES('block','01a264c7-ff72-75ff-822f-f4488ddff214','page','01a264c7-ff72-75fe-bec0-733fe708f1aa',4);
INSERT INTO row_versions VALUES('block','01a264c8-00d5-751f-9f5a-965a83cd7aed','page','01a264c7-ff72-75fe-bec0-733fe708f1aa',4);
INSERT INTO row_versions VALUES('page','01a264c8-00f4-75c1-a137-a7edfd8d90fb','page','01a264c8-00f4-75c1-a137-a7edfd8d90fb',5);
INSERT INTO row_versions VALUES('block','01a264c8-00f4-75c2-aed3-c43a9b2166b1','page','01a264c8-00f4-75c1-a137-a7edfd8d90fb',5);
INSERT INTO row_versions VALUES('pageIteration','01a264c8-011f-736a-9a41-76a14807f3d3','page','01a264c7-ff72-75fe-bec0-733fe708f1aa',6);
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
INSERT INTO sequence_times VALUES(29949785,1);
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
INSERT INTO text_moves VALUES('b:01a264c7-ff72-75ff-822f-f4488ddff214','01a264c7-ff72-7600-ba27-4df0c3ee3b0b',0,8,'b:01a264c8-00d5-751f-9f5a-965a83cd7aed','01a264c7-ff72-7600-ba27-4df0c3ee3b0b',1,4,1796987158756);
CREATE TABLE iteration_objects(
            hash TEXT PRIMARY KEY NOT NULL,
            bytes BLOB NOT NULL,
            size INTEGER NOT NULL,
            ref_count INTEGER NOT NULL);
INSERT INTO iteration_objects VALUES('350b3d805c6ade2d81cdfe3aab01f9a9eff234d75d3730ef4a2f68a75b2f86e6',x'7b226964223a2230316132363463372d666637322d373566662d383232662d663434383864646666323134222c2274657874223a224669787475726520626c6f636b2074657874227d',73,1);
INSERT INTO iteration_objects VALUES('de0a30516cdf55bb4c87389cad561da45b2028b615f020f18f941ce59437d361',x'7b226964223a2230316132363463382d303064352d373531662d396635612d393635613833636437616564222c2274657874223a222028747970656429227d',63,1);
INSERT INTO iteration_objects VALUES('644516f373e71594b1ff674dd0cbe6133c2418d89d199957b66e3f86de11514c',x'7b22706167654964223a2230316132363463372d666637322d373566652d626563302d373333666537303866316161222c227469746c65223a224669787475726520706167652028747970656429222c22626c6f636b73223a5b2233353062336438303563366164653264383163646665336161623031663961396566663233346437356433373330656634613266363861373562326638366536222c2264653061333035313663646635356262346338373338396361643536316461343562323032386236313566303230663138663934316365353934333764333631225d2c22617453657175656e6365223a362c2263617074757265644174223a313739363938373135383833367d',267,1);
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
