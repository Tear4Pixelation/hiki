PRAGMA foreign_keys=OFF;
BEGIN TRANSACTION;
CREATE TABLE users(id TEXT PRIMARY KEY, username TEXT NOT NULL UNIQUE, display_name TEXT NOT NULL,
          server_role TEXT NOT NULL, status TEXT NOT NULL, created_at INTEGER NOT NULL, password_changed_at INTEGER,
          failed_logins INTEGER NOT NULL DEFAULT 0, next_attempt_at INTEGER, last_login_at INTEGER,
          settings_json TEXT NOT NULL DEFAULT '{}', kind TEXT NOT NULL DEFAULT 'person');
INSERT INTO users VALUES('01a21eb7-d48c-739f-87e3-fb03ac24f33d','serveradmin','Admin','Admin','Active',1794823200000,1794823200000,0,NULL,1794823200000,'{}','admin');
INSERT INTO users VALUES('01a21eb7-d4be-7602-975a-a269518dc1b0','admin','The Admin','User','Active',1794823200000,1794823200000,0,NULL,1794823200000,'{}','person');
CREATE TABLE credentials(id TEXT PRIMARY KEY, user_id TEXT NOT NULL REFERENCES users(id), kind TEXT NOT NULL,
          data TEXT NOT NULL, created_at INTEGER NOT NULL, last_used_at INTEGER, used_at INTEGER);
INSERT INTO credentials VALUES('01a21eb7-d48d-764c-aa6b-51b5520340af','01a21eb7-d48c-739f-87e3-fb03ac24f33d','password','$argon2id$v=19$m=64,t=1,p=1$sO9RySvlj5Bvun2hQLRAhg$FX7a6BjOBPDCvdnpz8bYbeWiaOVhR78X4H1eckENW9E',1794823200000,NULL,NULL);
INSERT INTO credentials VALUES('01a21eb7-d4c3-70ee-86cf-3f2bebaabc92','01a21eb7-d4be-7602-975a-a269518dc1b0','password','$argon2id$v=19$m=64,t=1,p=1$yagntL86pmUrQR2fczak6g$iNeY3rj+5hY8X9eRs61EXJ0VwnA5cIYsq19sn661WWc',1794823200000,NULL,NULL);
CREATE TABLE sessions(id TEXT PRIMARY KEY, secret_hash TEXT NOT NULL UNIQUE, kind TEXT NOT NULL,
          user_id TEXT REFERENCES users(id), link_id TEXT, device_name TEXT NOT NULL, created_at INTEGER NOT NULL,
          last_seen_at INTEGER NOT NULL, last_seen_ip TEXT, expires_at INTEGER NOT NULL, idle_expires_at INTEGER NOT NULL,
          recent_auth_at INTEGER, rotated_at INTEGER, csrf_token TEXT NOT NULL, display_name TEXT, revoked_at INTEGER,
          revoked_reason TEXT, revoked_by_session TEXT);
INSERT INTO sessions VALUES('01a21eb7-d48e-775a-b116-5d8076788e50','ea10261718c8bab3e8b95e0e1a6f277b7d3de636820842c7daafe79b46d35724','Browser','01a21eb7-d48c-739f-87e3-fb03ac24f33d',NULL,'Browser',1794823200000,1794823200000,'192.0.2.0/24',1797415200000,1794866400000,1794823200000,NULL,'XYtRuBicHwR0cQtjPSVCHn9Z15ooo-9UmA62VG0C5sA',NULL,NULL,NULL,NULL);
INSERT INTO sessions VALUES('01a21eb7-d4c4-76c1-8a35-a0c8c67e9d2d','be17e7f80d9e9d47a6f5ad18234bb357acda33c834282ada325afeca5db2464b','Browser','01a21eb7-d4be-7602-975a-a269518dc1b0',NULL,'Browser',1794823200000,1794823200000,'192.0.2.0/24',1797415200000,1795428000000,1794823200000,NULL,'PqH15kIYj5--82ySppgA_ZgRHgLmoaJPoHGbPVqSdmI',NULL,NULL,NULL,NULL);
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
INSERT INTO organizations VALUES('01a21eb7-d4bf-7670-9f1d-9ed0163437b0','hiki.test',1794823200000,NULL,'{"allowGuests":true,"allowPublicLinks":true,"membersMayCreateWorkspaces":true,"require2fa":false,"membersMayCreateGroups":false}');
CREATE TABLE org_members(org_id TEXT NOT NULL REFERENCES organizations(id),
          user_id TEXT NOT NULL REFERENCES users(id), role TEXT NOT NULL, added_by TEXT, added_at INTEGER NOT NULL,
          PRIMARY KEY(org_id, user_id));
INSERT INTO org_members VALUES('01a21eb7-d4bf-7670-9f1d-9ed0163437b0','01a21eb7-d4be-7602-975a-a269518dc1b0','owner',NULL,1794823200000);
CREATE TABLE workspaces(id TEXT PRIMARY KEY, name TEXT NOT NULL, owner_kind TEXT NOT NULL,
          owner_id TEXT NOT NULL, created_at INTEGER NOT NULL, deleted_at INTEGER, quota_bytes INTEGER, org_access TEXT,
          join_role TEXT);
INSERT INTO workspaces VALUES('01a21eb7-d4db-77a1-b0a8-673b2179f12d','Personal','user','01a21eb7-d4be-7602-975a-a269518dc1b0',1794823200000,NULL,NULL,NULL,NULL);
CREATE TABLE workspace_index(user_id TEXT NOT NULL, workspace_id TEXT NOT NULL, relation TEXT NOT NULL,
          PRIMARY KEY(user_id, workspace_id));
INSERT INTO workspace_index VALUES('01a21eb7-d4be-7602-975a-a269518dc1b0','01a21eb7-d4db-77a1-b0a8-673b2179f12d','member');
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
INSERT INTO one_time_links VALUES('a2fa0f806ae0597c176fbbe6f6fac7f98ce8e4d406cbde28e46d15c1b73c8d04','01a21eb7-d16c-7363-988e-f3dbf33a8506','setup',NULL,'{}',NULL,1794823200000,NULL,1794823200000,NULL);
CREATE TABLE notifications(id TEXT PRIMARY KEY, user_id TEXT NOT NULL, kind TEXT NOT NULL,
          payload_json TEXT NOT NULL, created_at INTEGER NOT NULL, read_at INTEGER);
CREATE TABLE server_settings(key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE audit_events(id INTEGER PRIMARY KEY, at INTEGER NOT NULL, actor_user_id TEXT,
          actor_session_id TEXT, actor_kind TEXT NOT NULL, ip_coarse TEXT, org_id TEXT, workspace_id TEXT,
          action TEXT NOT NULL, target_kind TEXT, target_id TEXT, detail_json TEXT NOT NULL DEFAULT '{}');
INSERT INTO audit_events VALUES(1,1794823200000,NULL,NULL,'system',NULL,NULL,NULL,'setupLink.created','oneTimeLink','01a21eb7-d16c-7363-988e-f3dbf33a8506','{}');
INSERT INTO audit_events VALUES(2,1794823200000,NULL,NULL,'system',NULL,NULL,NULL,'adminAccount.created','user','01a21eb7-d48c-739f-87e3-fb03ac24f33d','{}');
INSERT INTO audit_events VALUES(3,1794823200000,'01a21eb7-d48c-739f-87e3-fb03ac24f33d','01a21eb7-d48e-775a-b116-5d8076788e50','user','192.0.2.0/24',NULL,NULL,'account.setupCompleted','user','01a21eb7-d48c-739f-87e3-fb03ac24f33d','{"firstAdmin":"true"}');
INSERT INTO audit_events VALUES(4,1794823200000,NULL,NULL,'system',NULL,'01a21eb7-d4bf-7670-9f1d-9ed0163437b0',NULL,'org.created','org','01a21eb7-d4bf-7670-9f1d-9ed0163437b0','{"members":"1"}');
INSERT INTO audit_events VALUES(5,1794823200000,'01a21eb7-d48c-739f-87e3-fb03ac24f33d','01a21eb7-d48e-775a-b116-5d8076788e50','user','192.0.2.0/24',NULL,NULL,'account.created','user','01a21eb7-d4be-7602-975a-a269518dc1b0','{"firstOwner":"true"}');
CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT NOT NULL);
INSERT INTO meta VALUES('schema_version','10');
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
INSERT INTO user_seen VALUES('01a21eb7-d4be-7602-975a-a269518dc1b0','workspace','01a21eb7-d4db-77a1-b0a8-673b2179f12d','',1794823200000);
CREATE TABLE org_blocks(org_id TEXT NOT NULL REFERENCES organizations(id), user_id TEXT NOT NULL REFERENCES users(id),
              blocked_by TEXT NOT NULL, blocked_at INTEGER NOT NULL, note TEXT, PRIMARY KEY(org_id, user_id));
CREATE TABLE org_identity_providers(id TEXT PRIMARY KEY, org_id TEXT NOT NULL REFERENCES organizations(id),
              kind TEXT NOT NULL, name TEXT NOT NULL, config_json TEXT NOT NULL DEFAULT '{}', scim_token_hash TEXT,
              group_mapping_json TEXT NOT NULL DEFAULT '{}', created_at INTEGER NOT NULL);
CREATE TABLE agents(id TEXT PRIMARY KEY, owner_user_id TEXT NOT NULL REFERENCES users(id), name TEXT NOT NULL,
              created_at INTEGER NOT NULL, deleted_at INTEGER);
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
COMMIT;
