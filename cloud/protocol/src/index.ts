export const PRODUCT = {
  zhName: "Demu互联",
  enName: "Demu Connect",
  repository: "demu-connect",
  version: "0.1.0-alpha.1",
  release: "V1 Alpha",
  site: "https://connect.handemu.com",
} as const;

export const PROTOCOL_VERSION = 1 as const;
export const MAX_EVENT_TTL_SECONDS = 7 * 24 * 60 * 60;
export const MAX_REALTIME_PAYLOAD_BYTES = 256 * 1024;

export const devicePlatforms = ["android", "web", "windows", "ubuntu", "ios-pwa"] as const;
export type DevicePlatform = (typeof devicePlatforms)[number];

export const trustStates = ["pending", "trusted", "revoked", "compromised"] as const;
export type TrustState = (typeof trustStates)[number];

export const relationshipTypes = ["same_account", "cross_account", "lan_guest"] as const;
export type RelationshipType = (typeof relationshipTypes)[number];

export const connectionPaths = ["lan", "p2p", "relay"] as const;
export type ConnectionPath = (typeof connectionPaths)[number];

export const permissionDecisions = ["deny", "metadata_only", "masked", "full", "ask_each"] as const;
export type PermissionDecision = (typeof permissionDecisions)[number];

export const permissionResults = [
  "deny",
  "require_confirmation",
  "allow_metadata",
  "allow_masked",
  "allow_full",
] as const;
export type PermissionResult = (typeof permissionResults)[number];

export const sensitiveKinds = [
  "otp",
  "password",
  "bank_card",
  "bank_message",
  "login_link",
  "reset_mail",
  "health",
  "private_notification",
  "specified_contact",
  "clipboard",
  "custom",
] as const;
export type SensitiveKind = (typeof sensitiveKinds)[number];

export const eventTypes = [
  "presence.heartbeat",
  "event.ack",
  "permission.updated",
  "authorization.revoked",
  "sms.received",
  "sms.send.requested",
  "sms.send.status",
  "notification.received",
  "clipboard.updated",
  "file.offer",
  "file.chunk.available",
  "file.status",
  "security.alert",
] as const;
export type EventType = (typeof eventTypes)[number];

export interface DeviceSummary {
  id: string;
  ownerUserId: string | null;
  displayName: string;
  platform: DevicePlatform;
  trustState: TrustState;
  riskState: "normal" | "restricted" | "quarantined";
  fingerprint: string;
  permissionVersion: number;
  capabilities: string[];
  lastSeenAt: string | null;
}

export interface AuthorizationGrant {
  id: string;
  ownerDeviceId: string;
  granteeDeviceId: string;
  relationshipType: RelationshipType;
  scopes: string[];
  direction: "one_way" | "bidirectional";
  version: number;
  state: "pending" | "active" | "expired" | "revoked";
  relayAllowed: boolean;
  expiresAt: string | null;
}

export interface PermissionRule {
  id: string;
  feature: string;
  action: string;
  principalType: "device" | "account" | "link" | "any";
  principalId: string | null;
  selectorType: "global" | "contact" | "phone" | "email" | "app" | "content_type";
  selectorValueHash: string | null;
  decision: PermissionDecision;
}

export interface PermissionSnapshot {
  ownerDeviceId: string;
  version: number;
  previousHash: string;
  policyHash: string;
  issuerDeviceId: string;
  issuerKeyVersion: number;
  signature: string;
  issuedAt: string;
  rules: PermissionRule[];
}

export interface RelayEnvelope {
  eventId: string;
  requestId: string;
  schemaVersion: typeof PROTOCOL_VERSION;
  type: EventType;
  originDeviceId: string;
  targetDeviceId: string;
  linkId: string;
  authorizationVersion: number;
  permissionVersion: number;
  keyId: string;
  path: ConnectionPath;
  createdAt: string;
  expiresAt: string;
  nonce: string;
  ciphertext: string;
  signature: string;
}

export interface SmsThreadSummary {
  id: string;
  sourceDeviceId: string;
  phoneNumberMasked: string;
  contactName: string | null;
  simSlot: number | null;
  lastMessageAt: string;
  unreadCount: number;
  privacy: "source_only" | "masked" | "full";
}

export interface SmsMessageMetadata {
  id: string;
  threadId: string;
  direction: "incoming" | "outgoing";
  simSlot: number | null;
  occurredAt: string;
  status: "queued" | "accepted" | "sent" | "delivered" | "failed" | "retrying";
  errorCode: string | null;
  contentEnvelope: string | null;
}

export const adminRoles = [
  "platform_owner",
  "system_operator",
  "user_support",
  "security_auditor",
  "readonly_observer",
] as const;
export type AdminRole = (typeof adminRoles)[number];

export const ADMIN_ROLE_SCOPES: Readonly<Record<AdminRole, readonly string[]>> = {
  platform_owner: [
    "platform.config.write",
    "platform.roles.write",
    "platform.quota.write",
    "admin.metadata.read",
    "audit.read",
    "audit.verify",
  ],
  system_operator: [
    "relay.manage",
    "platform.diagnostics.read",
    "platform.maintenance.write",
    "platform.quota.write",
    "admin.metadata.read",
  ],
  user_support: ["admin.metadata.read", "assistance.create", "assistance.read"],
  security_auditor: ["admin.metadata.read", "risk.read", "audit.read", "audit.verify", "audit.export"],
  readonly_observer: ["platform.metrics.read", "platform.diagnostics.read"],
};

export const FORBIDDEN_AUDIT_KEYS = new Set([
  "body",
  "content",
  "ciphertext",
  "plaintext",
  "subject",
  "attachment",
  "clipboard",
  "password",
  "secret",
  "token",
  "privateKey",
]);

const decisionRank: Record<PermissionDecision, number> = {
  deny: 0,
  metadata_only: 1,
  masked: 2,
  ask_each: 3,
  full: 4,
};

const decisionResult: Record<PermissionDecision, PermissionResult> = {
  deny: "deny",
  metadata_only: "allow_metadata",
  masked: "allow_masked",
  ask_each: "require_confirmation",
  full: "allow_full",
};

export function mostRestrictiveDecision(...decisions: PermissionDecision[]): PermissionDecision {
  if (decisions.length === 0) return "deny";
  return decisions.reduce((current, candidate) =>
    decisionRank[candidate] < decisionRank[current] ? candidate : current,
  );
}

export function resolvePermission(
  matchingRules: readonly PermissionRule[],
  sensitiveCeiling: PermissionDecision = "full",
): PermissionResult {
  if (matchingRules.length === 0) return "deny";
  const selectorSpecificity: Record<PermissionRule["selectorType"], number> = {
    global: 0,
    content_type: 1,
    app: 2,
    email: 3,
    contact: 3,
    phone: 3,
  };
  const mostSpecific = Math.max(...matchingRules.map((rule) => selectorSpecificity[rule.selectorType]));
  const decisions = matchingRules
    .filter((rule) => selectorSpecificity[rule.selectorType] === mostSpecific)
    .map((rule) => rule.decision);
  return decisionResult[mostRestrictiveDecision(...decisions, sensitiveCeiling)];
}

export function validateRelayEnvelope(envelope: RelayEnvelope, now = Date.now()): string[] {
  const errors: string[] = [];
  if (!eventTypes.includes(envelope.type)) errors.push("unknown_event_type");
  if (envelope.schemaVersion !== PROTOCOL_VERSION) errors.push("unsupported_schema_version");
  if (!envelope.eventId || !envelope.requestId) errors.push("missing_event_identity");
  if (!envelope.originDeviceId || !envelope.targetDeviceId || envelope.originDeviceId === envelope.targetDeviceId) {
    errors.push("invalid_route");
  }
  const createdAt = Date.parse(envelope.createdAt);
  const expiresAt = Date.parse(envelope.expiresAt);
  if (!Number.isFinite(createdAt) || !Number.isFinite(expiresAt)) errors.push("invalid_timestamp");
  if (createdAt > now + 5 * 60_000) errors.push("created_at_in_future");
  if (expiresAt <= now) errors.push("event_expired");
  if (expiresAt - createdAt > MAX_EVENT_TTL_SECONDS * 1000) errors.push("ttl_too_long");
  const estimatedBytes = Math.floor((envelope.ciphertext.length * 3) / 4);
  if (estimatedBytes > MAX_REALTIME_PAYLOAD_BYTES) {
    errors.push("payload_too_large");
  }
  if (envelope.authorizationVersion < 1 || envelope.permissionVersion < 1) errors.push("stale_version");
  return errors;
}

export function sanitizeAuditMetadata(value: unknown): unknown {
  if (Array.isArray(value)) return value.map(sanitizeAuditMetadata);
  if (value && typeof value === "object") {
    return Object.fromEntries(
      Object.entries(value as Record<string, unknown>)
        .filter(([key]) => !FORBIDDEN_AUDIT_KEYS.has(key))
        .map(([key, child]) => [key, sanitizeAuditMetadata(child)]),
    );
  }
  return value;
}
