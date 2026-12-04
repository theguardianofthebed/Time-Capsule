import { createHash, randomUUID } from "node:crypto";
import { buildTimeReminder, reminderLifetimeMs } from "./time-event.js";

/**
 * Scans due capsules in pages. Invoke from a trusted scheduler with Firebase Admin instances.
 * Registration writes are account-scoped. Only the server can read registrations and receipts.
 */
export async function dispatchTimeReminders({ db, messaging, now = Date.now }) {
    // Tests may supply a fixed Date or a ticking clock. Only the query uses the scan start time.
    const clock = typeof now === "function" ? now : () => now.getTime();
    const scanStart = clock();
    const query = db.collection("capsules")
        .where("lockMode", "==", "TIME").where("unlocked", "==", false)
        .where("unlockAt", ">", new Date(scanStart - reminderLifetimeMs))
        .where("unlockAt", "<=", new Date(scanStart)).orderBy("unlockAt").limit(100);
    let accepted = 0;
    let failed = 0;
    let page = await query.get();
    while (page.docs.length > 0) {
        for (const doc of page.docs) {
            const capsule = doc.data();
            if (typeof capsule.recipientId !== "string" ||
                !/^[\w-]{1,256}$/.test(capsule.recipientId)) continue;
            const devices = await db.collection("pushRegistrations").doc(capsule.recipientId)
                .collection("devices").get();
            for (const device of devices.docs) {
                try {
                    if (await dispatchDevice({ db, messaging, doc, device, clock })) accepted++;
                } catch {
                    failed++;
                }
            }
        }
        if (page.docs.length < 100) break;
        page = await query.startAfter(page.docs.at(-1)).get();
    }
    return { accepted, failed };
}

/** Reads the wire identity from a capsule/registration snapshot using trusted server time. */
function snapshotReminder(capsule, registration, nowMs) {
    return buildTimeReminder(capsule && { ...capsule, unlockAt: capsule.unlockAt?.toDate?.() },
        registration, nowMs);
}

/** Scopes the delivery receipt to one event and one installation binding. */
function receiptId(payload) {
    return createHash("sha256")
        .update(JSON.stringify([payload.eventId, payload.bindingId])).digest("hex");
}

/** Claims one event with a short lease so overlapping scheduler runs do not send it concurrently. */
async function dispatchDevice({ db, messaging, doc, device, clock }) {
    const candidate = snapshotReminder(doc.data(), device.data(), clock());
    if (!candidate || candidate.capsuleId !== doc.id) return false;
    const id = receiptId(candidate);
    const receipt = db.collection("pushDeliveryReceipts").doc(id);
    const lease = randomUUID();
    const claim = await db.runTransaction(async tx => {
        // Repeat scans of an accepted or leased delivery only need to read its receipt.
        const prior = (await tx.get(receipt)).data();
        if (prior?.accepted || prior?.leaseUntil?.toMillis() > clock()) return null;

        // A new delivery must still match the candidate. A rotated binding gets its own next scan.
        const fresh = (await tx.get(doc.ref)).data();
        const registration = (await tx.get(device.ref)).data();
        const payload = snapshotReminder(fresh, registration, clock());
        if (!payload || receiptId(payload) !== id ||
            !Number.isFinite(registration.updatedAt?.toMillis?.()) ||
            typeof registration.token !== "string" || !registration.token) return null;

        // Publishing commits two matching documents. Read only the pair identifiers from content.
        const contentRef = db.collection("protectedContent").doc(doc.id);
        const [content] = await tx.getAll(contentRef, { fieldMask: ["capsuleId", "snapshotDigest"] });
        if (typeof fresh.snapshotDigest !== "string" || !fresh.snapshotDigest ||
            content.get("capsuleId") !== doc.id ||
            content.get("snapshotDigest") !== fresh.snapshotDigest) return null;

        const leaseUntilMs = clock() + 120_000;
        tx.set(receipt, { lease, leaseUntil: new Date(leaseUntilMs),
            expiresAt: new Date(payload.expiresAt), accepted: false });
        return { receipt, token: registration.token, payload, leaseUntilMs };
    });
    if (!claim) return false;
    const sendTimeMs = clock();
    const ttl = Date.parse(claim.payload.expiresAt) - sendTimeMs;
    if (ttl <= 0 || sendTimeMs >= claim.leaseUntilMs) return false;

    try {
        await messaging.send({ token: claim.token, data: claim.payload, android: { ttl } });
    } catch (error) {
        if (error.code === "messaging/registration-token-not-registered" ||
            error.code === "messaging/invalid-registration-token") {
            // Token rotation may have replaced this document while FCM processed the message.
            await db.runTransaction(async tx => {
                const current = (await tx.get(device.ref)).data();
                if (current?.accountUid === claim.payload.accountUid &&
                    current.bindingId === claim.payload.bindingId && current.token === claim.token) {
                    tx.delete(device.ref);
                }
            });
        }
        // A temporary failure retains its short lease and may retry within the event window.
        throw error;
    }
    await db.runTransaction(async tx => {
        const record = (await tx.get(claim.receipt)).data();
        if (record?.lease === lease) tx.update(claim.receipt, { accepted: true });
    });
    return true;
}
