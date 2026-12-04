package com.example.timecapsule.data.push

import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.Duration

/** Stores reminder claims under the application's no-backup directory. */
class PrivatePushReceiptStore(
    private val root: File,
    private val maxFiles: Int = 512
) : PushReceiptStore {
    // Keep two full days of claims for the sender's maximum one-day validity window.
    private val retentionMillis = Duration.ofDays(2).toMillis()

    /** Compares a previous claim or persists the new fingerprint before a display attempt. */
    override fun claim(key: PushReceiptKey, fingerprint: String): PushClaimResult {
        val file = receipt(key)
        if (exists(file)) {
            return if (file.readFully().decodeToString() == fingerprint) {
                PushClaimResult.DUPLICATE
            } else PushClaimResult.CONFLICT
        }
        makeRoomForClaim()
        val stream = file.startWrite()
        try {
            stream.write(fingerprint.encodeToByteArray())
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
        // AtomicFile logs some rename failures instead of throwing them.
        if (file.readFully().decodeToString() != fingerprint) throw IOException("Receipt write failed")
        return PushClaimResult.CLAIMED
    }

    /**
     * Purges expired fingerprints across all account/binding directories before allocating a file.
     * A full store rejects new claims until space is available. Evicting an unexpired claim could
     * display the same reminder twice. Legacy fingerprints keep their original file timestamps.
     * The coordinator holds the session lock so no AtomicFile write is active during this sweep.
     */
    private fun makeRoomForClaim() {
        if (!root.exists()) return
        val cutoff = System.currentTimeMillis() - retentionMillis
        var retained = 0
        for (entry in root.walkBottomUp().onFail { _, error -> throw error }) {
            if (entry == root) continue
            if (entry.isDirectory) {
                if (entry.list()?.isEmpty() == true) entry.delete()
            } else if (entry.lastModified() in 1L..cutoff) {
                if (!entry.delete() && entry.exists()) throw IOException("Cannot prune reminder receipt")
            } else {
                retained++
            }
        }
        if (retained >= maxFiles) throw IOException("Reminder receipt capacity reached")
    }

    /** Removes the matching claim after a confirmed no-attempt result. */
    override fun releaseUnattempted(key: PushReceiptKey, fingerprint: String) {
        val file = receipt(key)
        if (exists(file) && file.readFully().decodeToString() == fingerprint) {
            file.delete()
            if (exists(file)) throw IOException("Receipt could not be removed")
        }
    }

    /** Includes backups recoverable by AtomicFile after an interrupted legacy write. */
    private fun exists(file: AtomicFile): Boolean =
        file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()

    /** Removes the retired account's receipts while the caller holds the session lock. */
    fun clearAccount(uid: String) {
        if (!File(root, digest(uid)).deleteRecursively()) throw IOException("Receipt cleanup failed")
    }

    /** Groups claims by hashed account so account cleanup can remove them without raw identifiers. */
    private fun receipt(key: PushReceiptKey): AtomicFile =
        AtomicFile(File(File(File(root, digest(key.accountUid)), digest(key.bindingId)),
            digest(key.eventId)))

    /** Encodes untrusted identifiers as safe, fixed-size path segments. */
    private fun digest(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
}
