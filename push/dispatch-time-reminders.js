import { createHash, randomUUID } from "node:crypto";
import { buildTimeReminder } from "./time-event.js";

/**
 * Scans due capsules in pages. Invoke from a trusted scheduler with Firebase Admin instances.
 * Registrations and delivery receipts are server-owned collections.
 */
export async function dispatchTimeReminders({ db, messaging, now = new Date() }) {
    const query = db.collection("capsules")
        .where("lockMode", "==", "TIME").where("unlocked", "==", false)
        .where("unlockAt", ">", new Date(now.getTime() - 86_400_000))
        .where("unlockAt", "<=", now).orderBy("unlockAt").limit(100);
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
                    if (await dispatchDevice({ db, messaging, doc, device, now })) accepted++;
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

/** Claims one event with a short lease so overlapping scheduler runs do not send it concurrently. */
async function dispatchDevice({ db, messaging, doc, device, now }) {
    const lease = randomUUID();
    const claim = await db.runTransaction(async tx => {
        const fresh = (await tx.get(doc.ref)).data();
        const registration = (await tx.get(device.ref)).data();
        const payload = buildTimeReminder(fresh && {
            ...fresh, capsuleId: doc.id, unlockAt: fresh.unlockAt?.toDate?.()
        }, registration, now.getTime());
        const updated = registration?.updatedAt?.toMillis?.();
        if (!payload || typeof registration.token !== "string" || !registration.token ||
            !Number.isFinite(updated) || updated < now.getTime() - 86_400_000) return null;
        const id = createHash("sha256").update(JSON.stringify([payload.eventId, payload.bindingId])).digest("hex");
        const receipt = db.collection("pushDeliveryReceipts").doc(id);
        const prior = (await tx.get(receipt)).data();
        if (prior?.accepted || prior?.leaseUntil?.toMillis() > now.getTime()) return null;
        tx.set(receipt, { lease, leaseUntil: new Date(now.getTime() + 120_000),
            expiresAt: new Date(payload.expiresAt), accepted: false });
        return { receipt, token: registration.token, payload };
    });
    if (!claim) return false;
    // Leave the lease on failure so a later invocation may retry the same event.
    // Client receipt deduplication also covers a lost response after FCM acceptance.
    await messaging.send({ token: claim.token, data: claim.payload, android: {
        ttl: new Date(claim.payload.expiresAt).getTime() - now.getTime()
    } });
    await db.runTransaction(async tx => {
        const record = (await tx.get(claim.receipt)).data();
        if (record?.lease === lease) tx.update(claim.receipt, { accepted: true });
    });
    return true;
}
