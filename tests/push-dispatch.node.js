import assert from "node:assert/strict";
import { test } from "node:test";
import { dispatchTimeReminders } from "../push/dispatch-time-reminders.js";
import { reminderLifetimeMs } from "../push/time-event.js";

const due = Date.parse("2026-12-01T00:00:00Z");
const capsulePath = "capsules/c1";
const devicePath = "pushRegistrations/recipient/devices/install";
const contentPath = "protectedContent/c1";

/** Represents only the timestamp methods used by the Admin SDK dispatch path. */
function timestamp(ms) {
    return { toMillis: () => ms, toDate: () => new Date(ms) };
}

/** Runs the public scheduler against an in-memory Firestore transaction and recording FCM sender. */
function fixture() {
    const rows = new Map([
        [capsulePath, { capsuleId: "c1", snapshotDigest: "digest", recipientId: "recipient",
            lockMode: "TIME", unlocked: false, unlockAt: timestamp(due) }],
        [contentPath, { capsuleId: "c1", snapshotDigest: "digest" }],
        [devicePath, { accountUid: "recipient", bindingId: "binding", token: "old", enabled: true,
            updatedAt: timestamp(due - 7 * reminderLifetimeMs) }]
    ]);
    const messages = [];
    const reads = [];
    const state = { nowMs: due, beforeClaim: () => {}, afterClaim: () => {}, beforeSend: () => {} };

    function reference(path) {
        return { path, collection: name => collection(path + "/" + name) };
    }
    function snapshot(path) {
        const row = rows.get(path);
        return { id: path.split("/").at(-1), ref: reference(path),
            data: () => row, get: field => row?.[field] };
    }
    function collection(path) {
        return {
            doc: id => reference(path + "/" + id),
            where() { return this; }, orderBy() { return this; }, limit() { return this; },
            get() {
                const paths = [...rows.keys()].filter(key =>
                    key.slice(0, key.lastIndexOf("/")) === path);
                return { docs: paths.map(snapshot) };
            }
        };
    }
    const db = {
        collection,
        async runTransaction(operation) {
            state.beforeClaim();
            const result = await operation({
                get(ref) {
                    reads.push(ref.path);
                    return snapshot(ref.path);
                },
                getAll(ref, options) {
                    reads.push(ref.path);
                    assert.deepEqual(options.fieldMask, ["capsuleId", "snapshotDigest"]);
                    return [snapshot(ref.path)];
                },
                set(ref, row) {
                    rows.set(ref.path, { ...row, leaseUntil: timestamp(row.leaseUntil.getTime()) });
                },
                update: (ref, changes) => Object.assign(rows.get(ref.path), changes),
                delete: ref => rows.delete(ref.path)
            });
            if (result?.receipt) state.afterClaim();
            return result;
        }
    };
    const messaging = { async send(message) { messages.push(message); state.beforeSend(); } };
    return { state, rows, reads, messages,
        dispatch: () => dispatchTimeReminders({ db, messaging, now: () => state.nowMs }) };
}

test("an active week-old registration gets one send with TTL measured at delivery", async () => {
    const { state, messages, dispatch } = fixture();
    state.afterClaim = () => { state.nowMs += 2000; };
    assert.deepEqual(await dispatch(), { accepted: 1, failed: 0 });
    assert.equal(messages[0].android.ttl, reminderLifetimeMs - 2000);
    assert.deepEqual(await dispatch(), { accepted: 0, failed: 0 });
    assert.equal(messages.length, 1);
});

test("missing or mismatched publication pairs cannot dispatch", async () => {
    const { rows, messages, dispatch } = fixture();
    rows.delete(contentPath);
    assert.deepEqual(await dispatch(), { accepted: 0, failed: 0 });
    rows.set(contentPath, { capsuleId: "c1", snapshotDigest: "different" });
    assert.deepEqual(await dispatch(), { accepted: 0, failed: 0 });
    assert.equal(messages.length, 0);
});

test("a slow claim never delivers with an expired event or expired lease", async () => {
    for (const timeAfterClaim of [due + reminderLifetimeMs, due + 120_000]) {
        const { state, messages, dispatch } = fixture();
        state.afterClaim = () => { state.nowMs = timeAfterClaim; };
        assert.deepEqual(await dispatch(), { accepted: 0, failed: 0 });
        assert.equal(messages.length, 0);
    }
});

test("a permanent token failure removes only the exact registration FCM rejected", async () => {
    for (const rotate of [false, true]) {
        const { state, rows, dispatch } = fixture();
        state.beforeSend = () => {
            if (rotate) rows.get(devicePath).token = "replacement";
            throw Object.assign(new Error("unregistered"),
                { code: "messaging/registration-token-not-registered" });
        };
        assert.deepEqual(await dispatch(), { accepted: 0, failed: 1 });
        assert.equal(rows.get(devicePath)?.token, rotate ? "replacement" : undefined);
    }
});

test("a transient error preserves the device and waits for the lease before retrying", async () => {
    const { state, rows, messages, dispatch } = fixture();
    state.beforeSend = () => { throw new Error("temporary service failure"); };
    assert.deepEqual(await dispatch(), { accepted: 0, failed: 1 });
    assert.equal(rows.get(devicePath).token, "old");
    state.beforeSend = () => {};
    assert.deepEqual(await dispatch(), { accepted: 0, failed: 0 });
    state.nowMs += 120_000;
    assert.deepEqual(await dispatch(), { accepted: 1, failed: 0 });
    assert.equal(messages.length, 2);
});

test("an accepted or actively leased candidate needs just one transaction read", async () => {
    for (const accepted of [true, false]) {
        const { state, reads, messages, dispatch } = fixture();
        if (!accepted) state.beforeSend = () => { throw new Error("temporary service failure"); };
        await dispatch();
        reads.length = 0;
        assert.deepEqual(await dispatch(), { accepted: 0, failed: 0 });
        assert.equal(messages.length, 1);
        assert.equal(reads.length, 1);
        assert.match(reads[0], /^pushDeliveryReceipts\/[a-f0-9]{64}$/);
    }
});

test("a binding rotated after the scan waits for the next pass and gets its own receipt", async () => {
    const { state, rows, messages, dispatch } = fixture();
    state.beforeClaim = () => {
        rows.set(devicePath, { ...rows.get(devicePath), bindingId: "rotated", token: "new" });
        state.beforeClaim = () => {};
    };
    assert.deepEqual(await dispatch(), { accepted: 0, failed: 0 });
    assert.equal(messages.length, 0);
    assert.deepEqual(await dispatch(), { accepted: 1, failed: 0 });
    assert.equal(messages[0].data.bindingId, "rotated");
    assert.equal(messages[0].token, "new");
    assert.deepEqual(await dispatch(), { accepted: 0, failed: 0 });
});
