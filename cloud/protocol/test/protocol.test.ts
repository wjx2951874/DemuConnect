import assert from "node:assert/strict";
import test from "node:test";

import {
  mostRestrictiveDecision,
  resolvePermission,
  sanitizeAuditMetadata,
  validateRelayEnvelope,
  type PermissionRule,
  type RelayEnvelope,
} from "../src/index.js";

test("explicit and sensitive restrictions win", () => {
  assert.equal(mostRestrictiveDecision("full", "masked"), "masked");
  const rules: PermissionRule[] = [
    {
      id: "global",
      feature: "sms",
      action: "read",
      principalType: "any",
      principalId: null,
      selectorType: "global",
      selectorValueHash: null,
      decision: "full",
    },
    {
      id: "phone",
      feature: "sms",
      action: "read",
      principalType: "device",
      principalId: "web-1",
      selectorType: "phone",
      selectorValueHash: "hash",
      decision: "masked",
    },
  ];
  assert.equal(resolvePermission(rules), "allow_masked");
  assert.equal(resolvePermission(rules, "metadata_only"), "allow_metadata");
});

test("relay envelope rejects expiration, stale versions and oversized payload", () => {
  const now = Date.now();
  const envelope: RelayEnvelope = {
    eventId: "event-1",
    requestId: "request-1",
    schemaVersion: 1,
    type: "sms.received",
    originDeviceId: "android-1",
    targetDeviceId: "web-1",
    linkId: "link-1",
    authorizationVersion: 0,
    permissionVersion: 0,
    keyId: "key-1",
    path: "relay",
    createdAt: new Date(now - 60_000).toISOString(),
    expiresAt: new Date(now - 1).toISOString(),
    nonce: "nonce",
    ciphertext: "a".repeat(400_000),
    signature: "signature",
  };
  const errors = validateRelayEnvelope(envelope, now);
  assert.ok(errors.includes("event_expired"));
  assert.ok(errors.includes("stale_version"));
  assert.ok(errors.includes("payload_too_large"));
});

test("audit sanitization removes content-bearing keys recursively", () => {
  assert.deepEqual(
    sanitizeAuditMetadata({ status: "sent", body: "secret", nested: { token: "x", errorCode: null } }),
    { status: "sent", nested: { errorCode: null } },
  );
});
