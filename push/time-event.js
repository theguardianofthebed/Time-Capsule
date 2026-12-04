import { createHash } from "node:crypto";

const identifier = /^[A-Za-z0-9_-]{1,256}$/;
export const reminderLifetimeMs = 24 * 60 * 60 * 1000;

/**
 * Builds a data-only event from committed server metadata and an authenticated registration.
 * Callers supply trusted server time and normalize Firestore Timestamp values to Date.
 * The fixed expiry keeps retry payloads and their fingerprints stable.
 */
export function buildTimeReminder(capsule, registration, nowMs) {
    if (capsule?.lockMode !== "TIME" || capsule.unlocked !== false ||
        registration?.enabled !== true || registration.accountUid !== capsule.recipientId ||
        !(capsule.unlockAt instanceof Date) || !Number.isFinite(nowMs)) return null;
    const { capsuleId, recipientId } = capsule;
    const { bindingId } = registration;
    if (![capsuleId, recipientId, bindingId].every(
        value => typeof value === "string" && identifier.test(value)
    )) return null;
    const due = capsule.unlockAt.getTime();
    const expiry = due + reminderLifetimeMs;
    if (!Number.isFinite(due) || !Number.isFinite(new Date(expiry).getTime()) ||
        nowMs < due || nowMs >= expiry) return null;
    const eventId = createHash("sha256")
        .update(JSON.stringify(["TIME_REMINDER", capsuleId, recipientId, due]))
        .digest("hex");
    return {
        schemaVersion: "1", eventType: "TIME_REMINDER", eventId, capsuleId,
        accountUid: recipientId, bindingId, notBefore: capsule.unlockAt.toISOString(),
        expiresAt: new Date(expiry).toISOString()
    };
}
