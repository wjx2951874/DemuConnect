PRAGMA foreign_keys = ON;

CREATE TABLE IF NOT EXISTS schema_migrations (
  version INTEGER PRIMARY KEY,
  name TEXT NOT NULL,
  applied_at TEXT NOT NULL
);

CREATE TABLE users (
  id TEXT PRIMARY KEY,
  account_subject TEXT NOT NULL UNIQUE,
  display_name TEXT NOT NULL,
  status TEXT NOT NULL CHECK (status IN ('active', 'suspended', 'deleted')),
  account_security_version INTEGER NOT NULL DEFAULT 1,
  created_at TEXT NOT NULL,
  updated_at TEXT NOT NULL
);

CREATE TABLE admins (
  user_id TEXT PRIMARY KEY REFERENCES users(id),
  role TEXT NOT NULL CHECK (role IN ('platform_owner', 'system_operator', 'user_support', 'security_auditor', 'readonly_observer')),
  enabled INTEGER NOT NULL DEFAULT 1 CHECK (enabled IN (0, 1)),
  created_at TEXT NOT NULL
);

CREATE TABLE devices (
  id TEXT PRIMARY KEY,
  owner_user_id TEXT REFERENCES users(id),
  display_name TEXT NOT NULL,
  platform TEXT NOT NULL CHECK (platform IN ('android', 'web', 'windows', 'ubuntu', 'ios-pwa')),
  device_class TEXT NOT NULL,
  enrollment_type TEXT NOT NULL CHECK (enrollment_type IN ('account', 'lan_guest')),
  trust_state TEXT NOT NULL CHECK (trust_state IN ('pending', 'trusted', 'revoked', 'compromised')),
  risk_state TEXT NOT NULL DEFAULT 'normal' CHECK (risk_state IN ('normal', 'restricted', 'quarantined')),
  security_version INTEGER NOT NULL DEFAULT 1,
  permission_version INTEGER NOT NULL DEFAULT 1,
  capabilities_json TEXT NOT NULL DEFAULT '[]',
  last_seen_at TEXT,
  revoked_at TEXT,
  revoked_reason TEXT,
  created_at TEXT NOT NULL
);
CREATE INDEX devices_owner_idx ON devices(owner_user_id, trust_state);

CREATE TABLE device_keys (
  device_id TEXT NOT NULL REFERENCES devices(id),
  key_version INTEGER NOT NULL,
  signing_algorithm TEXT NOT NULL,
  signing_public_jwk TEXT NOT NULL,
  agreement_algorithm TEXT NOT NULL,
  agreement_public_jwk TEXT NOT NULL,
  fingerprint TEXT NOT NULL UNIQUE,
  activated_at TEXT NOT NULL,
  retired_at TEXT,
  revoked_at TEXT,
  PRIMARY KEY (device_id, key_version)
);

CREATE TABLE device_links (
  id TEXT PRIMARY KEY,
  left_device_id TEXT NOT NULL REFERENCES devices(id),
  right_device_id TEXT NOT NULL REFERENCES devices(id),
  relationship_type TEXT NOT NULL CHECK (relationship_type IN ('same_account', 'cross_account', 'lan_guest')),
  state TEXT NOT NULL CHECK (state IN ('pending', 'active', 'expired', 'revoked')),
  authorization_version INTEGER NOT NULL DEFAULT 1,
  relay_allowed INTEGER NOT NULL DEFAULT 1 CHECK (relay_allowed IN (0, 1)),
  expires_at TEXT,
  revoked_at TEXT,
  created_at TEXT NOT NULL,
  CHECK (left_device_id <> right_device_id),
  UNIQUE (left_device_id, right_device_id)
);

CREATE TABLE pairing_sessions (
  id TEXT PRIMARY KEY,
  mode TEXT NOT NULL CHECK (mode IN ('same_account', 'cross_account', 'lan_guest')),
  creator_device_id TEXT NOT NULL REFERENCES devices(id),
  target_account_subject TEXT,
  code_hash TEXT NOT NULL,
  server_nonce TEXT NOT NULL,
  requested_scopes_json TEXT NOT NULL,
  attempt_count INTEGER NOT NULL DEFAULT 0,
  max_attempts INTEGER NOT NULL DEFAULT 5,
  expires_at TEXT NOT NULL,
  consumed_at TEXT,
  confirmed_at TEXT,
  created_at TEXT NOT NULL
);

CREATE TABLE authorizations (
  id TEXT PRIMARY KEY,
  link_id TEXT NOT NULL REFERENCES device_links(id),
  owner_device_id TEXT NOT NULL REFERENCES devices(id),
  grantee_device_id TEXT NOT NULL REFERENCES devices(id),
  scopes_json TEXT NOT NULL,
  direction TEXT NOT NULL CHECK (direction IN ('one_way', 'bidirectional')),
  version INTEGER NOT NULL DEFAULT 1,
  state TEXT NOT NULL CHECK (state IN ('pending', 'active', 'expired', 'revoked')),
  expires_at TEXT,
  revoked_at TEXT,
  revoked_reason TEXT,
  created_at TEXT NOT NULL,
  updated_at TEXT NOT NULL,
  CHECK (owner_device_id <> grantee_device_id)
);
CREATE INDEX authorizations_devices_idx ON authorizations(owner_device_id, grantee_device_id, state);

CREATE TABLE permission_snapshots (
  owner_device_id TEXT NOT NULL REFERENCES devices(id),
  version INTEGER NOT NULL,
  previous_hash TEXT NOT NULL,
  policy_hash TEXT NOT NULL,
  canonical_policy_json TEXT NOT NULL,
  issuer_device_id TEXT NOT NULL REFERENCES devices(id),
  issuer_key_version INTEGER NOT NULL,
  signature TEXT NOT NULL,
  issued_at TEXT NOT NULL,
  superseded_at TEXT,
  PRIMARY KEY (owner_device_id, version)
);

CREATE TABLE permission_rules (
  id TEXT PRIMARY KEY,
  owner_device_id TEXT NOT NULL,
  snapshot_version INTEGER NOT NULL,
  feature TEXT NOT NULL,
  action TEXT NOT NULL,
  principal_type TEXT NOT NULL CHECK (principal_type IN ('device', 'account', 'link', 'any')),
  principal_id TEXT,
  selector_type TEXT NOT NULL CHECK (selector_type IN ('global', 'contact', 'phone', 'email', 'app', 'content_type')),
  selector_value_hash TEXT,
  decision TEXT NOT NULL CHECK (decision IN ('deny', 'metadata_only', 'masked', 'full', 'ask_each')),
  FOREIGN KEY (owner_device_id, snapshot_version) REFERENCES permission_snapshots(owner_device_id, version)
);

CREATE TABLE relay_events (
  event_id TEXT NOT NULL,
  request_id TEXT NOT NULL,
  origin_device_id TEXT NOT NULL REFERENCES devices(id),
  target_device_id TEXT NOT NULL REFERENCES devices(id),
  link_id TEXT NOT NULL REFERENCES device_links(id),
  type TEXT NOT NULL,
  schema_version INTEGER NOT NULL,
  authorization_version INTEGER NOT NULL,
  permission_version INTEGER NOT NULL,
  key_id TEXT NOT NULL,
  path TEXT NOT NULL CHECK (path IN ('lan', 'p2p', 'relay')),
  ciphertext TEXT NOT NULL,
  nonce TEXT NOT NULL,
  signature TEXT NOT NULL,
  created_at TEXT NOT NULL,
  expires_at TEXT NOT NULL,
  attempt_count INTEGER NOT NULL DEFAULT 0,
  acked_at TEXT,
  PRIMARY KEY (origin_device_id, event_id)
);
CREATE INDEX relay_target_queue_idx ON relay_events(target_device_id, acked_at, expires_at);

CREATE TABLE sms_threads (
  id TEXT PRIMARY KEY,
  owner_user_id TEXT NOT NULL REFERENCES users(id),
  source_device_id TEXT NOT NULL REFERENCES devices(id),
  phone_number_hash TEXT NOT NULL,
  phone_number_masked TEXT NOT NULL,
  contact_name_envelope TEXT,
  sim_slot INTEGER,
  privacy TEXT NOT NULL CHECK (privacy IN ('source_only', 'masked', 'full')),
  last_message_at TEXT NOT NULL,
  unread_count INTEGER NOT NULL DEFAULT 0,
  created_at TEXT NOT NULL
);

CREATE TABLE sms_messages (
  id TEXT PRIMARY KEY,
  event_id TEXT NOT NULL UNIQUE,
  thread_id TEXT NOT NULL REFERENCES sms_threads(id),
  direction TEXT NOT NULL CHECK (direction IN ('incoming', 'outgoing')),
  sim_slot INTEGER,
  content_envelope TEXT,
  content_hash TEXT,
  status TEXT NOT NULL CHECK (status IN ('queued', 'accepted', 'sent', 'delivered', 'failed', 'retrying')),
  error_code TEXT,
  retry_count INTEGER NOT NULL DEFAULT 0,
  occurred_at TEXT NOT NULL,
  updated_at TEXT NOT NULL
);

CREATE TABLE notification_items (
  id TEXT PRIMARY KEY,
  owner_user_id TEXT NOT NULL REFERENCES users(id),
  source_device_id TEXT NOT NULL REFERENCES devices(id),
  category TEXT NOT NULL,
  title_envelope TEXT,
  content_envelope TEXT,
  deep_link TEXT NOT NULL,
  reply_capable INTEGER NOT NULL DEFAULT 0 CHECK (reply_capable IN (0, 1)),
  privacy TEXT NOT NULL,
  created_at TEXT NOT NULL,
  read_at TEXT
);

CREATE TABLE clipboard_events (
  id TEXT PRIMARY KEY,
  owner_user_id TEXT NOT NULL REFERENCES users(id),
  origin_device_id TEXT NOT NULL REFERENCES devices(id),
  content_hash TEXT NOT NULL,
  content_type TEXT NOT NULL,
  content_envelope TEXT,
  remote_write INTEGER NOT NULL DEFAULT 0 CHECK (remote_write IN (0, 1)),
  created_at TEXT NOT NULL,
  UNIQUE (origin_device_id, content_hash)
);

CREATE TABLE file_transfers (
  id TEXT PRIMARY KEY,
  owner_user_id TEXT NOT NULL REFERENCES users(id),
  origin_device_id TEXT NOT NULL REFERENCES devices(id),
  target_device_id TEXT NOT NULL REFERENCES devices(id),
  file_name_envelope TEXT NOT NULL,
  content_type TEXT NOT NULL,
  total_bytes INTEGER NOT NULL,
  chunk_size INTEGER NOT NULL,
  completed_bytes INTEGER NOT NULL DEFAULT 0,
  sha256 TEXT NOT NULL,
  path TEXT NOT NULL CHECK (path IN ('lan', 'p2p', 'relay')),
  state TEXT NOT NULL CHECK (state IN ('offered', 'accepted', 'transferring', 'paused', 'verifying', 'completed', 'failed', 'expired')),
  resume_offset INTEGER NOT NULL DEFAULT 0,
  expires_at TEXT NOT NULL,
  created_at TEXT NOT NULL,
  updated_at TEXT NOT NULL
);

CREATE TABLE integration_accounts (
  id TEXT PRIMARY KEY,
  owner_user_id TEXT NOT NULL REFERENCES users(id),
  provider TEXT NOT NULL CHECK (provider IN ('gmail', 'outlook', 'imap_smtp', 'bark', 'fcm')),
  display_name TEXT NOT NULL,
  configuration_envelope TEXT,
  state TEXT NOT NULL CHECK (state IN ('unconfigured', 'configured', 'error', 'disabled')),
  last_test_at TEXT,
  last_error_code TEXT,
  created_at TEXT NOT NULL,
  updated_at TEXT NOT NULL
);

CREATE TABLE assistance_requests (
  id TEXT PRIMARY KEY,
  admin_user_id TEXT NOT NULL REFERENCES users(id),
  target_user_id TEXT NOT NULL REFERENCES users(id),
  request_type TEXT NOT NULL,
  reason TEXT NOT NULL,
  state TEXT NOT NULL CHECK (state IN ('pending', 'approved', 'rejected', 'expired', 'cancelled')),
  expires_at TEXT NOT NULL,
  decided_by_device_id TEXT REFERENCES devices(id),
  decided_at TEXT,
  created_at TEXT NOT NULL
);

CREATE TABLE platform_settings (
  key TEXT PRIMARY KEY,
  value_json TEXT NOT NULL,
  version INTEGER NOT NULL DEFAULT 1,
  updated_by TEXT,
  updated_at TEXT NOT NULL
);

CREATE TABLE audit_chain_heads (
  chain_id TEXT PRIMARY KEY,
  last_sequence INTEGER NOT NULL,
  last_hash TEXT NOT NULL,
  key_id TEXT NOT NULL,
  updated_at TEXT NOT NULL
);

CREATE TABLE audit_records (
  id TEXT PRIMARY KEY,
  sequence INTEGER NOT NULL,
  event_id TEXT NOT NULL UNIQUE,
  chain_id TEXT NOT NULL REFERENCES audit_chain_heads(chain_id),
  actor_type TEXT NOT NULL,
  actor_id TEXT,
  actor_role TEXT,
  actor_device_id TEXT,
  target_type TEXT NOT NULL,
  target_id TEXT,
  action TEXT NOT NULL,
  before_json TEXT,
  after_json TEXT,
  occurred_at TEXT NOT NULL,
  ip TEXT,
  user_agent TEXT,
  reason TEXT,
  request_id TEXT NOT NULL,
  outcome TEXT NOT NULL,
  error_code TEXT,
  key_id TEXT NOT NULL,
  previous_hash TEXT NOT NULL,
  record_hash TEXT NOT NULL UNIQUE,
  UNIQUE (chain_id, sequence)
);

CREATE TRIGGER audit_records_no_update
BEFORE UPDATE ON audit_records
BEGIN
  SELECT RAISE(ABORT, 'audit_records are append-only');
END;

CREATE TRIGGER audit_records_no_delete
BEFORE DELETE ON audit_records
BEGIN
  SELECT RAISE(ABORT, 'audit_records are append-only');
END;

INSERT INTO audit_chain_heads(chain_id, last_sequence, last_hash, key_id, updated_at)
VALUES ('platform', 0, printf('%064d', 0), 'audit-v1', CURRENT_TIMESTAMP);

INSERT INTO platform_settings(key, value_json, version, updated_at) VALUES
  ('maintenance', '{"enabled":false,"message":""}', 1, CURRENT_TIMESTAMP),
  ('relay', '{"offlineTtlHours":24,"maxEventBytes":262144,"ratePerMinute":120}', 1, CURRENT_TIMESTAMP),
  ('files', '{"maxFileBytes":104857600,"relayQuotaBytes":1073741824}', 1, CURRENT_TIMESTAMP),
  ('clients', '{"minimumAndroidVersion":"0.1.0-alpha.1"}', 1, CURRENT_TIMESTAMP);
