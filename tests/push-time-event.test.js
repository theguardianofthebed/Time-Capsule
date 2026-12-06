import { expect, it } from "vitest";
import { buildTimeReminder } from "../push/time-event.js";

const capsule = { capsuleId: "capsule-1", recipientId: "recipient-1", lockMode: "TIME",
    unlocked: false, unlockAt: new Date("2026-12-01T00:00:00Z") };
const binding = { accountUid: "recipient-1", bindingId: "binding-1", enabled: true };
const due = capsule.unlockAt.getTime();

it("builds stable content-free routing data for a due TIME capsule", () => {
    const payload = buildTimeReminder({ ...capsule, title: "Private title" }, binding, due);
    expect(payload).toEqual({
        schemaVersion: "1", eventType: "TIME_REMINDER", eventId: payload.eventId,
        capsuleId: capsule.capsuleId, accountUid: binding.accountUid, bindingId: binding.bindingId,
        notBefore: "2026-12-01T00:00:00.000Z", expiresAt: "2026-12-02T00:00:00.000Z"
    });
    expect(buildTimeReminder(capsule, binding, due + 1000)).toEqual(payload);
});

it("rejects early, expired, unlocked and non-TIME capsules", () => {
    expect(buildTimeReminder(capsule, binding, due - 1)).toBeNull();
    expect(buildTimeReminder(capsule, binding, due + 86_400_000)).toBeNull();
    expect(buildTimeReminder({ ...capsule, unlocked: true }, binding, due)).toBeNull();
    expect(buildTimeReminder({ ...capsule, lockMode: "BOTH" }, binding, due)).toBeNull();
});

it("rejects disabled, mismatched and malformed registrations", () => {
    expect(buildTimeReminder(capsule, { ...binding, enabled: false }, due)).toBeNull();
    expect(buildTimeReminder(capsule, { ...binding, accountUid: "other" }, due)).toBeNull();
    expect(buildTimeReminder(capsule, { ...binding, bindingId: "../bad" }, due)).toBeNull();
});
