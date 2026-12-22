PRAGMA foreign_keys=OFF;
BEGIN TRANSACTION;
CREATE TABLE users(id TEXT PRIMARY KEY, username TEXT NOT NULL UNIQUE, display_name TEXT NOT NULL,
          server_role TEXT NOT NULL, status TEXT NOT NULL, created_at INTEGER NOT NULL, password_changed_at INTEGER,
          failed_logins INTEGER NOT NULL DEFAULT 0, next_attempt_at INTEGER, last_login_at INTEGER,
          settings_json TEXT NOT NULL DEFAULT '{}', kind TEXT NOT NULL DEFAULT 'person');
INSERT INTO users VALUES('01a1f5d9-6da8-74d0-bc08-f437debfacec','serveradmin','Admin','Admin','Active',1794823200000,1794823200000,0,NULL,1794823200000,'{}','admin');
INSERT INTO users VALUES('01a1f5d9-6dd8-70ad-9909-63f4521f2388','admin','The Admin','User','Active',1794823200000,1794823200000,0,NULL,1794823200000,'{}','person');
CREATE TABLE credentials(id TEXT PRIMARY KEY, user_id TEXT NOT NULL REFERENCES users(id), kind TEXT NOT NULL,
          data TEXT NOT NULL, created_at INTEGER NOT NULL, last_used_at INTEGER, used_at INTEGER);
INSERT INTO credentials VALUES('01a1f5d9-6dab-7007-8f1f-75a416686265','01a1f5d9-6da8-74d0-bc08-f437debfacec','password','$argon2id$v=19$m=64,t=1,p=1$6h34pIIdQf6UmoWEsZcc6Q$76lHF/mbP4nqU12wDS8+VdGHX/CK8050S4Uv41tfqbc',1794823200000,NULL,NULL);
INSERT INTO credentials VALUES('01a1f5d9-6ddc-7358-befe-b84e11dd9884','01a1f5d9-6dd8-70ad-9909-63f4521f2388','password','$argon2id$v=19$m=64,t=1,p=1$Sz2aFMVkAmwQ0SFGhnx75Q$dcVUVs9EnFSj+fcC7H/ihoyJYEQVPL3c1EgKXZ+Kk14',1794823200000,NULL,NULL);
CREATE TABLE sessions(id TEXT PRIMARY KEY, secret_hash TEXT NOT NULL UNIQUE, kind TEXT NOT NULL,
          user_id TEXT REFERENCES users(id), link_id TEXT, device_name TEXT NOT NULL, created_at INTEGER NOT NULL,
          last_seen_at INTEGER NOT NULL, last_seen_ip TEXT, expires_at INTEGER NOT NULL, idle_expires_at INTEGER NOT NULL,
          recent_auth_at INTEGER, rotated_at INTEGER, csrf_token TEXT NOT NULL, display_name TEXT, revoked_at INTEGER,
          revoked_reason TEXT, revoked_by_session TEXT);
INSERT INTO sessions VALUES('01a1f5d9-6dac-70a6-89ee-54e3efd76b46','223a82385ae8c47189a1894ccd1d75b6f7795c86302ddf5194a57950fedf3539','Browser','01a1f5d9-6da8-74d0-bc08-f437debfacec',NULL,'Browser',1794823200000,1794823200000,'192.0.2.0/24',1797415200000,1794866400000,1794823200000,NULL,'UvbXZyScUb9ozDNHIL3zcODbVo1pt555PS5o7dSJ0qY',NULL,NULL,NULL,NULL);
INSERT INTO sessions VALUES('01a1f5d9-6ddc-7359-b17e-3dc446fee3c7','62b8a5d8a77c4936d4c3e974fca9e2352d28501329c81d5589120b01242b7ecb','Browser','01a1f5d9-6dd8-70ad-9909-63f4521f2388',NULL,'Browser',1794823200000,1794823200000,'192.0.2.0/24',1797415200000,1795428000000,1794823200000,NULL,'gLgehrw1ffv3mSYyMY5ueGCn_RHICfpPc-p3ez_Jtoo',NULL,NULL,NULL,NULL);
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
INSERT INTO organizations VALUES('01a1f5d9-6dd8-70ae-be1a-73f0ef85a311','hiki.test',1794823200000,NULL,'{"allowGuests":true,"allowPublicLinks":true,"membersMayCreateWorkspaces":true,"require2fa":false,"membersMayCreateGroups":false}');
CREATE TABLE org_members(org_id TEXT NOT NULL REFERENCES organizations(id),
          user_id TEXT NOT NULL REFERENCES users(id), role TEXT NOT NULL, added_by TEXT, added_at INTEGER NOT NULL,
          PRIMARY KEY(org_id, user_id));
INSERT INTO org_members VALUES('01a1f5d9-6dd8-70ae-be1a-73f0ef85a311','01a1f5d9-6dd8-70ad-9909-63f4521f2388','owner',NULL,1794823200000);
CREATE TABLE workspaces(id TEXT PRIMARY KEY, name TEXT NOT NULL, owner_kind TEXT NOT NULL,
          owner_id TEXT NOT NULL, created_at INTEGER NOT NULL, deleted_at INTEGER, quota_bytes INTEGER, org_access TEXT,
          join_role TEXT);
INSERT INTO workspaces VALUES('01a1f5d9-6df2-7457-8e0e-29219cb56f1a','Personal','user','01a1f5d9-6dd8-70ad-9909-63f4521f2388',1794823200000,NULL,NULL,NULL,NULL);
CREATE TABLE workspace_index(user_id TEXT NOT NULL, workspace_id TEXT NOT NULL, relation TEXT NOT NULL,
          PRIMARY KEY(user_id, workspace_id));
INSERT INTO workspace_index VALUES('01a1f5d9-6dd8-70ad-9909-63f4521f2388','01a1f5d9-6df2-7457-8e0e-29219cb56f1a','member');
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
INSERT INTO one_time_links VALUES('6e1e60f744589e735e1e882c89efb8aaaa0d8ab491dccce5f66b993d5a9f2472','01a1f5d9-6a78-7739-9429-3e7c7820246c','setup',NULL,'{}',NULL,1794823200000,NULL,1794823200000,NULL);
CREATE TABLE notifications(id TEXT PRIMARY KEY, user_id TEXT NOT NULL, kind TEXT NOT NULL,
          payload_json TEXT NOT NULL, created_at INTEGER NOT NULL, read_at INTEGER);
CREATE TABLE server_settings(key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE audit_events(id INTEGER PRIMARY KEY, at INTEGER NOT NULL, actor_user_id TEXT,
          actor_session_id TEXT, actor_kind TEXT NOT NULL, ip_coarse TEXT, org_id TEXT, workspace_id TEXT,
          action TEXT NOT NULL, target_kind TEXT, target_id TEXT, detail_json TEXT NOT NULL DEFAULT '{}');
INSERT INTO audit_events VALUES(1,1794823200000,NULL,NULL,'system',NULL,NULL,NULL,'setupLink.created','oneTimeLink','01a1f5d9-6a78-7739-9429-3e7c7820246c','{}');
INSERT INTO audit_events VALUES(2,1794823200000,NULL,NULL,'system',NULL,NULL,NULL,'adminAccount.created','user','01a1f5d9-6da8-74d0-bc08-f437debfacec','{}');
INSERT INTO audit_events VALUES(3,1794823200000,'01a1f5d9-6da8-74d0-bc08-f437debfacec','01a1f5d9-6dac-70a6-89ee-54e3efd76b46','user','192.0.2.0/24',NULL,NULL,'account.setupCompleted','user','01a1f5d9-6da8-74d0-bc08-f437debfacec','{"firstAdmin":"true"}');
INSERT INTO audit_events VALUES(4,1794823200000,NULL,NULL,'system',NULL,'01a1f5d9-6dd8-70ae-be1a-73f0ef85a311',NULL,'org.created','org','01a1f5d9-6dd8-70ae-be1a-73f0ef85a311','{"members":"1"}');
INSERT INTO audit_events VALUES(5,1794823200000,'01a1f5d9-6da8-74d0-bc08-f437debfacec','01a1f5d9-6dac-70a6-89ee-54e3efd76b46','user','192.0.2.0/24',NULL,NULL,'account.created','user','01a1f5d9-6dd8-70ad-9909-63f4521f2388','{"firstOwner":"true"}');
CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT NOT NULL);
INSERT INTO meta VALUES('schema_version','7');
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
INSERT INTO user_seen VALUES('01a1f5d9-6dd8-70ad-9909-63f4521f2388','workspace','01a1f5d9-6df2-7457-8e0e-29219cb56f1a','',1794823200000);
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
COMMIT;
