PRAGMA foreign_keys=OFF;
BEGIN TRANSACTION;
CREATE TABLE users(id TEXT PRIMARY KEY, username TEXT NOT NULL UNIQUE, display_name TEXT NOT NULL,
          server_role TEXT NOT NULL, status TEXT NOT NULL, created_at INTEGER NOT NULL, password_changed_at INTEGER,
          failed_logins INTEGER NOT NULL DEFAULT 0, next_attempt_at INTEGER, last_login_at INTEGER,
          settings_json TEXT NOT NULL DEFAULT '{}', kind TEXT NOT NULL DEFAULT 'person', account_type TEXT NOT NULL DEFAULT 'member', remove_after INTEGER, invited_by TEXT, no_access_since INTEGER);
INSERT INTO users VALUES('01a2a810-68b3-77b0-a745-236f84e63aa3','serveradmin','Admin','Admin','Active',1794823200000,1794823200000,0,NULL,1794823200000,'{}','admin','member',NULL,NULL,NULL);
INSERT INTO users VALUES('01a2a810-68ed-746e-93fe-19963d67ca3d','admin','The Admin','User','Active',1794823200000,1794823200000,0,NULL,1794823200000,'{}','person','member',NULL,NULL,NULL);
CREATE TABLE credentials(id TEXT PRIMARY KEY, user_id TEXT NOT NULL REFERENCES users(id), kind TEXT NOT NULL,
          data TEXT NOT NULL, created_at INTEGER NOT NULL, last_used_at INTEGER, used_at INTEGER);
INSERT INTO credentials VALUES('01a2a810-68b4-7106-885f-125347438328','01a2a810-68b3-77b0-a745-236f84e63aa3','password','$argon2id$v=19$m=64,t=1,p=1$QXACCCu7wzD2jzSDhk6qFw$XAQK8QZFb7oI8RD7YSwHSisqifHqCAfjd9OINJbjGq4',1794823200000,NULL,NULL);
INSERT INTO credentials VALUES('01a2a810-68f2-7086-a7af-ca323df5d9e7','01a2a810-68ed-746e-93fe-19963d67ca3d','password','$argon2id$v=19$m=64,t=1,p=1$AMOBBOxsxtHmAdSvas8KeA$6b0Z4tmVp/ydIPhjbutBl2Ng0GGWKYjT/gCxYvXFmdg',1794823200000,NULL,NULL);
CREATE TABLE sessions(id TEXT PRIMARY KEY, secret_hash TEXT NOT NULL UNIQUE, kind TEXT NOT NULL,
          user_id TEXT REFERENCES users(id), link_id TEXT, device_name TEXT NOT NULL, created_at INTEGER NOT NULL,
          last_seen_at INTEGER NOT NULL, last_seen_ip TEXT, expires_at INTEGER NOT NULL, idle_expires_at INTEGER NOT NULL,
          recent_auth_at INTEGER, rotated_at INTEGER, csrf_token TEXT NOT NULL, display_name TEXT, revoked_at INTEGER,
          revoked_reason TEXT, revoked_by_session TEXT);
INSERT INTO sessions VALUES('01a2a810-68b5-7793-83dd-c254215cc90a','5c724d0fc586ebf8ba72fb788e9ef33f4f0f48f4ba177964b23f4015507c7a9b','Browser','01a2a810-68b3-77b0-a745-236f84e63aa3',NULL,'Browser',1794823200000,1794823200000,'192.0.2.0/24',1797415200000,1794866400000,1794823200000,NULL,'VSDr5yxnbBSCYg90cp7Ez2_FsggiIPRla4zGTU5QqpI',NULL,NULL,NULL,NULL);
INSERT INTO sessions VALUES('01a2a810-68f3-746f-8a54-ca385733b157','a99e2c7572864db6966a1b453c66b8efd5e3535a8fdd09e3c00a40554d18bf7a','Browser','01a2a810-68ed-746e-93fe-19963d67ca3d',NULL,'Browser',1794823200000,1794823200000,'192.0.2.0/24',1797415200000,1795428000000,1794823200000,NULL,'RLW9ub0YShfjd3WblRIKj43VRNU2hSqyLyZ6Flt_D3Y',NULL,NULL,NULL,NULL);
CREATE TABLE retired_session_secrets(secret_hash TEXT PRIMARY KEY, session_id TEXT NOT NULL,
          valid_until INTEGER NOT NULL);
CREATE TABLE login_challenges(id TEXT PRIMARY KEY, user_id TEXT NOT NULL, state TEXT NOT NULL,
          attempts INTEGER NOT NULL, expires_at INTEGER NOT NULL, next_path TEXT, session_kind TEXT NOT NULL DEFAULT 'Browser');
CREATE TABLE app_requests(id TEXT PRIMARY KEY, challenge TEXT NOT NULL, redirect TEXT NOT NULL,
          device_name TEXT NOT NULL, state TEXT, login_hint TEXT, created_at INTEGER NOT NULL, expires_at INTEGER NOT NULL);
CREATE TABLE app_codes(code_hash TEXT PRIMARY KEY, user_id TEXT NOT NULL, challenge TEXT NOT NULL,
          device_name TEXT NOT NULL, redirect TEXT NOT NULL, expires_at INTEGER NOT NULL);
CREATE TABLE organizations(id TEXT PRIMARY KEY, name TEXT NOT NULL, created_at INTEGER NOT NULL,
          deleted_at INTEGER, settings_json TEXT NOT NULL DEFAULT '{}');
INSERT INTO organizations VALUES('01a2a810-68ee-7687-ac54-ff68e61691f9','hiki.test',1794823200000,NULL,'{"allowGuests":true,"allowPublicLinks":true,"membersMayCreateWorkspaces":true,"require2fa":false,"membersMayCreateGroups":false,"allowPublishing":true,"membersMayInviteGuests":true,"guestsPerMember":20,"checks":{"linksUnused":{"on":true,"days":90},"includeSignedIn":false,"linksNoExpiry":{"on":true,"days":182},"linksExpiring":{"on":true,"days":7},"guestsRemoval":{"on":true,"days":7},"agentKeys":{"on":true,"days":14},"quietComments":{"on":false,"days":30},"tellAdmins":false}}');
CREATE TABLE org_members(org_id TEXT NOT NULL REFERENCES organizations(id),
          user_id TEXT NOT NULL REFERENCES users(id), role TEXT NOT NULL, added_by TEXT, added_at INTEGER NOT NULL,
          PRIMARY KEY(org_id, user_id));
INSERT INTO org_members VALUES('01a2a810-68ee-7687-ac54-ff68e61691f9','01a2a810-68ed-746e-93fe-19963d67ca3d','owner',NULL,1794823200000);
CREATE TABLE workspaces(id TEXT PRIMARY KEY, name TEXT NOT NULL, owner_kind TEXT NOT NULL,
          owner_id TEXT NOT NULL, created_at INTEGER NOT NULL, deleted_at INTEGER, quota_bytes INTEGER, org_access TEXT,
          join_role TEXT);
INSERT INTO workspaces VALUES('01a2a810-6915-7529-918c-b1eda58152e9','Personal','user','01a2a810-68ed-746e-93fe-19963d67ca3d',1794823200000,NULL,NULL,NULL,NULL);
CREATE TABLE workspace_index(user_id TEXT NOT NULL, workspace_id TEXT NOT NULL, relation TEXT NOT NULL,
          PRIMARY KEY(user_id, workspace_id));
INSERT INTO workspace_index VALUES('01a2a810-68ed-746e-93fe-19963d67ca3d','01a2a810-6915-7529-918c-b1eda58152e9','member');
CREATE TABLE links(id TEXT PRIMARY KEY, workspace_id TEXT NOT NULL, target_kind TEXT NOT NULL,
          target_id TEXT NOT NULL, options_json TEXT NOT NULL DEFAULT '{}', audience TEXT NOT NULL, password_hash TEXT,
          expires_at INTEGER, token_hash TEXT NOT NULL UNIQUE, status TEXT NOT NULL, created_by TEXT NOT NULL,
          created_at INTEGER NOT NULL, revoked_at INTEGER, failed_unlocks INTEGER NOT NULL DEFAULT 0,
          next_unlock_at INTEGER, token_sealed TEXT, last_used_at INTEGER);
CREATE TABLE link_unlocks(session_id TEXT NOT NULL, link_id TEXT NOT NULL, at INTEGER NOT NULL,
          PRIMARY KEY(session_id, link_id));
CREATE TABLE kept_links(user_id TEXT NOT NULL, link_id TEXT NOT NULL, at INTEGER NOT NULL, PRIMARY KEY(user_id, link_id));
CREATE TABLE one_time_links(token_hash TEXT PRIMARY KEY, id TEXT NOT NULL UNIQUE, kind TEXT NOT NULL,
          user_id TEXT, payload_json TEXT NOT NULL, created_by TEXT, created_at INTEGER NOT NULL, expires_at INTEGER,
          used_at INTEGER, revoked_at INTEGER);
INSERT INTO one_time_links VALUES('86935efef367d55b74deef8ae15252d8f3d1c2092888b81a41d7f6dcdece42ac','01a2a810-655c-7585-9eb4-16e0ad9db70b','setup',NULL,'{}',NULL,1794823200000,NULL,1794823200000,NULL);
CREATE TABLE notifications(id TEXT PRIMARY KEY, user_id TEXT NOT NULL, kind TEXT NOT NULL,
          payload_json TEXT NOT NULL, created_at INTEGER NOT NULL, read_at INTEGER, source_key TEXT, workspace_id TEXT,
          page_id TEXT, thread_id TEXT, archived_at INTEGER, version INTEGER NOT NULL DEFAULT 0);
CREATE TABLE server_settings(key TEXT PRIMARY KEY, value TEXT NOT NULL);
INSERT INTO server_settings VALUES('notifications.keysRekeyedS6','done');
CREATE TABLE audit_events(id INTEGER PRIMARY KEY, at INTEGER NOT NULL, actor_user_id TEXT,
          actor_session_id TEXT, actor_kind TEXT NOT NULL, ip_coarse TEXT, org_id TEXT, workspace_id TEXT,
          action TEXT NOT NULL, target_kind TEXT, target_id TEXT, detail_json TEXT NOT NULL DEFAULT '{}');
INSERT INTO audit_events VALUES(1,1794823200000,NULL,NULL,'system',NULL,NULL,NULL,'setupLink.created','oneTimeLink','01a2a810-655c-7585-9eb4-16e0ad9db70b','{}');
INSERT INTO audit_events VALUES(2,1794823200000,NULL,NULL,'system',NULL,NULL,NULL,'adminAccount.created','user','01a2a810-68b3-77b0-a745-236f84e63aa3','{}');
INSERT INTO audit_events VALUES(3,1794823200000,'01a2a810-68b3-77b0-a745-236f84e63aa3','01a2a810-68b5-7793-83dd-c254215cc90a','user','192.0.2.0/24',NULL,NULL,'account.setupCompleted','user','01a2a810-68b3-77b0-a745-236f84e63aa3','{"firstAdmin":"true"}');
INSERT INTO audit_events VALUES(4,1794823200000,NULL,NULL,'system',NULL,'01a2a810-68ee-7687-ac54-ff68e61691f9',NULL,'org.created','org','01a2a810-68ee-7687-ac54-ff68e61691f9','{"members":"1"}');
INSERT INTO audit_events VALUES(5,1794823200000,'01a2a810-68b3-77b0-a745-236f84e63aa3','01a2a810-68b5-7793-83dd-c254215cc90a','user','192.0.2.0/24',NULL,NULL,'account.created','user','01a2a810-68ed-746e-93fe-19963d67ca3d','{"firstOwner":"true"}');
INSERT INTO audit_events VALUES(6,1794823200000,NULL,NULL,'system',NULL,NULL,NULL,'publish.addressAdded','publishAddress','01a2a810-6bee-72b6-b8a2-f12757935c1d','{"host":"docs.fixture.example"}');
INSERT INTO audit_events VALUES(7,1794823200000,NULL,NULL,'system',NULL,NULL,NULL,'publish.addressStateChanged','publishAddress','01a2a810-6bee-72b6-b8a2-f12757935c1d','{"host":"docs.fixture.example","state":"ready","warning":"false"}');
CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT NOT NULL);
INSERT INTO meta VALUES('schema_version','17');
CREATE TABLE template_shares(id TEXT PRIMARY KEY, workspace_id TEXT NOT NULL, type_ids_json TEXT NOT NULL,
          audience TEXT NOT NULL, created_by TEXT NOT NULL, created_at INTEGER NOT NULL, revoked_at INTEGER);
CREATE TABLE groups(id TEXT PRIMARY KEY, scope_kind TEXT NOT NULL, scope_id TEXT NOT NULL, name TEXT NOT NULL,
              name_key TEXT NOT NULL, description TEXT, created_by TEXT, created_at INTEGER NOT NULL, sso_provider_id TEXT,
              sso_external_id TEXT, sso_via TEXT, sso_synced_at INTEGER, promoted_from TEXT);
CREATE TABLE group_members(group_id TEXT NOT NULL REFERENCES groups(id) ON DELETE CASCADE,
              user_id TEXT NOT NULL REFERENCES users(id), source TEXT NOT NULL, source_id TEXT, added_by TEXT,
              added_at INTEGER NOT NULL, PRIMARY KEY(group_id, user_id));
CREATE TABLE group_managers(group_id TEXT NOT NULL REFERENCES groups(id) ON DELETE CASCADE,
              user_id TEXT NOT NULL REFERENCES users(id), added_by TEXT, added_at INTEGER NOT NULL, PRIMARY KEY(group_id, user_id));
CREATE TABLE invite_links(id TEXT PRIMARY KEY, scope_kind TEXT NOT NULL, scope_id TEXT NOT NULL,
              token_hash TEXT NOT NULL UNIQUE, token_sealed TEXT NOT NULL, payload_json TEXT NOT NULL,
              max_uses INTEGER NOT NULL CHECK(max_uses BETWEEN 1 AND 1000), use_count INTEGER NOT NULL DEFAULT 0,
              allow_new_accounts INTEGER NOT NULL DEFAULT 0, expires_at INTEGER NOT NULL, created_by TEXT NOT NULL,
              created_at INTEGER NOT NULL, revoked_at INTEGER, revoked_by TEXT);
CREATE TABLE invite_link_uses(link_id TEXT NOT NULL REFERENCES invite_links(id), user_id TEXT NOT NULL,
              used_at INTEGER NOT NULL, new_account INTEGER NOT NULL, state TEXT NOT NULL, applied_json TEXT,
              PRIMARY KEY(link_id, user_id));
CREATE TABLE user_hidden(user_id TEXT NOT NULL, kind TEXT NOT NULL, workspace_id TEXT NOT NULL,
              page_id TEXT NOT NULL DEFAULT '', hidden_at INTEGER NOT NULL, PRIMARY KEY(user_id, kind, workspace_id, page_id));
CREATE TABLE user_seen(user_id TEXT NOT NULL, kind TEXT NOT NULL, workspace_id TEXT NOT NULL,
              page_id TEXT NOT NULL DEFAULT '', seen_at INTEGER NOT NULL, PRIMARY KEY(user_id, kind, workspace_id, page_id));
INSERT INTO user_seen VALUES('01a2a810-68ed-746e-93fe-19963d67ca3d','workspace','01a2a810-6915-7529-918c-b1eda58152e9','',1794823200000);
CREATE TABLE org_blocks(org_id TEXT NOT NULL REFERENCES organizations(id), user_id TEXT NOT NULL REFERENCES users(id),
              blocked_by TEXT NOT NULL, blocked_at INTEGER NOT NULL, note TEXT, PRIMARY KEY(org_id, user_id));
CREATE TABLE org_identity_providers(id TEXT PRIMARY KEY, org_id TEXT NOT NULL REFERENCES organizations(id),
              kind TEXT NOT NULL, name TEXT NOT NULL, config_json TEXT NOT NULL DEFAULT '{}', scim_token_hash TEXT,
              group_mapping_json TEXT NOT NULL DEFAULT '{}', created_at INTEGER NOT NULL);
CREATE TABLE agents(id TEXT PRIMARY KEY, owner_user_id TEXT NOT NULL REFERENCES users(id), name TEXT NOT NULL,
              created_at INTEGER NOT NULL, deleted_at INTEGER, may_read_inbox INTEGER NOT NULL DEFAULT 0);
CREATE TABLE agent_keys(id TEXT PRIMARY KEY, agent_id TEXT NOT NULL REFERENCES agents(id), name TEXT NOT NULL,
              secret_hash TEXT NOT NULL UNIQUE, created_at INTEGER NOT NULL, expires_at INTEGER, last_used_at INTEGER,
              revoked_at INTEGER);
CREATE TABLE agent_workspaces(agent_id TEXT NOT NULL REFERENCES agents(id), workspace_id TEXT NOT NULL,
              PRIMARY KEY(agent_id, workspace_id));
CREATE TABLE oauth_clients(id TEXT PRIMARY KEY, kind TEXT NOT NULL, name TEXT NOT NULL, client_uri TEXT,
              redirect_uris_json TEXT NOT NULL, created_at INTEGER NOT NULL, expires_at INTEGER, last_used_at INTEGER);
CREATE TABLE oauth_requests(id_hash TEXT PRIMARY KEY, client_id TEXT NOT NULL, redirect_uri TEXT NOT NULL,
              state TEXT, code_challenge TEXT NOT NULL, scope TEXT NOT NULL, resource TEXT NOT NULL, created_at INTEGER NOT NULL,
              expires_at INTEGER NOT NULL);
CREATE TABLE oauth_connections(id TEXT PRIMARY KEY, agent_id TEXT NOT NULL REFERENCES agents(id),
              client_id TEXT NOT NULL, client_name TEXT NOT NULL, client_host TEXT NOT NULL, redirect_host TEXT NOT NULL,
              scope TEXT NOT NULL, created_at INTEGER NOT NULL, last_used_at INTEGER, revoked_at INTEGER);
CREATE TABLE oauth_codes(code_hash TEXT PRIMARY KEY, connection_id TEXT NOT NULL, family_id TEXT NOT NULL,
              client_id TEXT NOT NULL, redirect_uri TEXT NOT NULL, code_challenge TEXT NOT NULL, scope TEXT NOT NULL,
              resource TEXT NOT NULL, expires_at INTEGER NOT NULL, used_at INTEGER);
CREATE TABLE oauth_tokens(token_hash TEXT PRIMARY KEY, kind TEXT NOT NULL, connection_id TEXT NOT NULL,
              family_id TEXT NOT NULL, scope TEXT NOT NULL, resource TEXT NOT NULL, created_at INTEGER NOT NULL,
              expires_at INTEGER NOT NULL, rotated_at INTEGER, revoked_at INTEGER);
CREATE TABLE workspace_moves(id TEXT PRIMARY KEY, source_id TEXT NOT NULL, target_id TEXT NOT NULL,
              mode TEXT NOT NULL, actor_user_id TEXT NOT NULL, state TEXT NOT NULL, record_json TEXT NOT NULL,
              undo_of TEXT, created_at INTEGER NOT NULL, finished_at INTEGER);
CREATE TABLE user_preferences(user_id TEXT NOT NULL REFERENCES users(id), key TEXT NOT NULL,
              value TEXT NOT NULL, updated_at INTEGER NOT NULL, PRIMARY KEY(user_id, key));
CREATE TABLE inbox_versions(user_id TEXT PRIMARY KEY, version INTEGER NOT NULL, floor INTEGER NOT NULL DEFAULT 0);
CREATE TABLE notification_tombstones(user_id TEXT NOT NULL, id TEXT NOT NULL, version INTEGER NOT NULL,
              at INTEGER NOT NULL, PRIMARY KEY(user_id, id));
CREATE TABLE page_follows(user_id TEXT NOT NULL, workspace_id TEXT NOT NULL, page_id TEXT NOT NULL,
              state TEXT NOT NULL, reason TEXT NOT NULL, at INTEGER NOT NULL, PRIMARY KEY(user_id, workspace_id, page_id));
INSERT INTO page_follows VALUES('01a2a810-68ed-746e-93fe-19963d67ca3d','01a2a810-6915-7529-918c-b1eda58152e9','01a2a810-6980-75da-be95-0f4620608234','follow','author',1794823200000);
INSERT INTO page_follows VALUES('01a2a810-68ed-746e-93fe-19963d67ca3d','01a2a810-6915-7529-918c-b1eda58152e9','01a2a810-6b19-72c0-a46c-c588099f80f7','follow','author',1794823200000);
CREATE TABLE thread_mutes(user_id TEXT NOT NULL, workspace_id TEXT NOT NULL, thread_id TEXT NOT NULL,
              at INTEGER NOT NULL, PRIMARY KEY(user_id, workspace_id, thread_id));
CREATE TABLE publications(id TEXT PRIMARY KEY, workspace_id TEXT NOT NULL, root_page_id TEXT, scope TEXT NOT NULL,
              slug TEXT, status TEXT NOT NULL, live_version_id TEXT, listed INTEGER NOT NULL DEFAULT 0,
              properties_shown INTEGER NOT NULL DEFAULT 0, site_name TEXT NOT NULL, language TEXT NOT NULL,
              created_by TEXT NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, unpublished_at INTEGER, address_id TEXT, offline_reason TEXT, offline_from TEXT);
CREATE TABLE publication_slugs(slug TEXT PRIMARY KEY, publication_id TEXT NOT NULL, retired_at INTEGER NOT NULL);
CREATE TABLE published_versions(id TEXT PRIMARY KEY, publication_id TEXT NOT NULL, label TEXT NOT NULL,
              note TEXT NOT NULL DEFAULT '', created_by TEXT NOT NULL, created_at INTEGER NOT NULL, model_json TEXT NOT NULL,
              model_hash TEXT NOT NULL, page_count INTEGER NOT NULL, deleted_at INTEGER, iteration_id TEXT);
CREATE TABLE published_files(version_id TEXT NOT NULL, path TEXT NOT NULL, blob_hash TEXT NOT NULL,
              content_type TEXT NOT NULL, size INTEGER NOT NULL, PRIMARY KEY(version_id, path));
CREATE TABLE published_pages(version_id TEXT NOT NULL, page_id TEXT NOT NULL, slug TEXT NOT NULL,
              title TEXT NOT NULL, parent_id TEXT, description TEXT, first_image TEXT, content_hash TEXT NOT NULL,
              file TEXT NOT NULL, position INTEGER NOT NULL, PRIMARY KEY(version_id, page_id));
CREATE TABLE published_page_slugs(publication_id TEXT NOT NULL, slug TEXT NOT NULL, page_id TEXT NOT NULL, pinned INTEGER NOT NULL DEFAULT 0,
              PRIMARY KEY(publication_id, slug));
CREATE TABLE workspace_publish_settings(workspace_id TEXT PRIMARY KEY, allow_publishing INTEGER NOT NULL, last_address_id TEXT);
CREATE TABLE scheduled_jobs(id TEXT PRIMARY KEY, kind TEXT NOT NULL, owner_id TEXT, workspace_id TEXT,
              page_id TEXT, block_id TEXT, run_at INTEGER NOT NULL, state TEXT NOT NULL, subject_state TEXT,
              payload_json TEXT NOT NULL DEFAULT '{}', attempts INTEGER NOT NULL DEFAULT 0, lease_until INTEGER,
              last_run_at INTEGER, last_error TEXT, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL);
INSERT INTO scheduled_jobs VALUES('check:links-unused','check',NULL,NULL,NULL,NULL,1794884400000,'pending',NULL,'{}',0,NULL,NULL,NULL,1794823200000,1794823200000);
INSERT INTO scheduled_jobs VALUES('check:links-no-expiry','check',NULL,NULL,NULL,NULL,1794884400000,'pending',NULL,'{}',0,NULL,NULL,NULL,1794823200000,1794823200000);
INSERT INTO scheduled_jobs VALUES('check:links-expiring','check',NULL,NULL,NULL,NULL,1794884400000,'pending',NULL,'{}',0,NULL,NULL,NULL,1794823200000,1794823200000);
INSERT INTO scheduled_jobs VALUES('check:guests-removal','check',NULL,NULL,NULL,NULL,1794884400000,'pending',NULL,'{}',0,NULL,NULL,NULL,1794823200000,1794823200000);
INSERT INTO scheduled_jobs VALUES('check:agent-keys','check',NULL,NULL,NULL,NULL,1794884400000,'pending',NULL,'{}',0,NULL,NULL,NULL,1794823200000,1794823200000);
INSERT INTO scheduled_jobs VALUES('check:quiet-comments','check',NULL,NULL,NULL,NULL,1795428000000,'pending',NULL,'{}',0,NULL,NULL,NULL,1794823200000,1794823200000);
INSERT INTO scheduled_jobs VALUES('check:files-unused','check',NULL,NULL,NULL,NULL,1794884400000,'pending',NULL,'{}',0,NULL,NULL,NULL,1794823200000,1794823200000);
INSERT INTO scheduled_jobs VALUES('system:iteration-retention','iterationRetention',NULL,NULL,NULL,NULL,1794886200000,'pending',NULL,'{}',0,NULL,NULL,NULL,1794823200000,1794823200000);
INSERT INTO scheduled_jobs VALUES('system:publish-address-check','publishAddressCheck',NULL,NULL,NULL,NULL,1794887100000,'pending',NULL,'{}',0,NULL,NULL,NULL,1794823200000,1794823200000);
CREATE TABLE link_usage(link_id TEXT NOT NULL, week TEXT NOT NULL, opens INTEGER NOT NULL,
              PRIMARY KEY(link_id, week));
CREATE TABLE check_findings(check_name TEXT NOT NULL, subject_id TEXT NOT NULL, org_id TEXT, workspace_id TEXT,
              found_at INTEGER NOT NULL, detail_json TEXT NOT NULL, state TEXT NOT NULL, kept_until INTEGER, kept_by TEXT,
              never_ask INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(check_name, subject_id));
CREATE TABLE publish_addresses(id TEXT PRIMARY KEY, host TEXT NOT NULL UNIQUE, state TEXT NOT NULL,
              checked_at INTEGER, warning_since INTEGER, added_at INTEGER NOT NULL, added_by TEXT, https_state TEXT,
              https_checked_at INTEGER, https_failing_since INTEGER);
INSERT INTO publish_addresses VALUES('01a2a810-6bee-72b6-b8a2-f12757935c1d','docs.fixture.example','ready',1794823200000,NULL,1794823200000,NULL,NULL,NULL,NULL);
CREATE TABLE publish_address_grants(address_id TEXT PRIMARY KEY, workspace_id TEXT NOT NULL,
              granted_at INTEGER NOT NULL, granted_by TEXT);
CREATE TABLE slug_history(address_id TEXT NOT NULL, path TEXT NOT NULL, publication_id TEXT NOT NULL,
              retired_at INTEGER NOT NULL, PRIMARY KEY(address_id, path));
CREATE INDEX credentials_user ON credentials(user_id, kind);
CREATE INDEX sessions_user ON sessions(user_id, revoked_at);
CREATE INDEX sessions_link ON sessions(link_id, revoked_at);
CREATE INDEX retired_session_secrets_session ON retired_session_secrets(session_id);
CREATE INDEX org_members_user ON org_members(user_id);
CREATE INDEX workspaces_owner ON workspaces(owner_kind, owner_id);
CREATE INDEX links_target ON links(workspace_id, target_kind, target_id);
CREATE INDEX one_time_links_kind ON one_time_links(kind, used_at, revoked_at);
CREATE INDEX notifications_user ON notifications(user_id, created_at);
CREATE INDEX audit_at ON audit_events(at);
CREATE INDEX audit_org ON audit_events(org_id, at);
CREATE INDEX workspaces_org_access ON workspaces(owner_kind, owner_id, deleted_at);
CREATE INDEX template_shares_workspace ON template_shares(workspace_id, revoked_at);
CREATE INDEX audit_actor_action ON audit_events(actor_user_id, action, workspace_id);
CREATE INDEX kept_links_link ON kept_links(link_id);
CREATE UNIQUE INDEX groups_name ON groups(scope_kind, scope_id, name_key);
CREATE UNIQUE INDEX groups_sso ON groups(sso_provider_id, sso_external_id) WHERE sso_provider_id IS NOT NULL;
CREATE INDEX group_members_user ON group_members(user_id);
CREATE INDEX invite_links_scope ON invite_links(scope_kind, scope_id);
CREATE INDEX org_identity_providers_org ON org_identity_providers(org_id);
CREATE INDEX agents_owner ON agents(owner_user_id, deleted_at);
CREATE INDEX agent_keys_agent ON agent_keys(agent_id, revoked_at);
CREATE INDEX oauth_connections_agent ON oauth_connections(agent_id, revoked_at);
CREATE INDEX oauth_tokens_connection ON oauth_tokens(connection_id);
CREATE INDEX oauth_tokens_family ON oauth_tokens(family_id);
CREATE INDEX workspace_moves_state ON workspace_moves(state);
CREATE UNIQUE INDEX notifications_source ON notifications(user_id, source_key);
CREATE INDEX notifications_page ON notifications(workspace_id, page_id);
CREATE INDEX notifications_version ON notifications(user_id, version);
CREATE INDEX notification_tombstones_at ON notification_tombstones(at);
CREATE INDEX page_follows_page ON page_follows(workspace_id, page_id, state);
CREATE UNIQUE INDEX publications_root ON publications(workspace_id, COALESCE(root_page_id, ''));
CREATE UNIQUE INDEX published_versions_label ON published_versions(publication_id, label);
CREATE INDEX published_files_blob ON published_files(blob_hash);
CREATE INDEX published_pages_slug ON published_pages(version_id, slug);
CREATE INDEX users_remove_after ON users(remove_after) WHERE remove_after IS NOT NULL;
CREATE INDEX scheduled_jobs_due ON scheduled_jobs(state, run_at);
CREATE INDEX scheduled_jobs_owner ON scheduled_jobs(owner_id, state, run_at);
CREATE INDEX scheduled_jobs_page ON scheduled_jobs(workspace_id, page_id);
CREATE INDEX check_findings_org ON check_findings(org_id, state);
CREATE INDEX publish_address_grants_workspace ON publish_address_grants(workspace_id);
CREATE UNIQUE INDEX publications_address_slug ON publications(COALESCE(address_id, ''), slug) WHERE slug IS NOT NULL;
CREATE INDEX publications_address ON publications(address_id) WHERE address_id IS NOT NULL;
COMMIT;
