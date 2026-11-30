package com.example.timecapsule.data.push

import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Stores reminder claims under the application's no-backup directory. */
class PrivatePushReceiptStore(private val root: File) : PushReceiptStore {
    /** Compares a previous claim or persists the new fingerprint before a display attempt. */
    override fun claim(key: PushReceiptKey, fingerprint: String): PushClaimResult {
        val file = receipt(key)
        if (exists(file)) {
            return if (file.readFully().decodeToString() == fingerprint) {
                PushClaimResult.DUPLICATE
            } else PushClaimResult.CONFLICT
        }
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
