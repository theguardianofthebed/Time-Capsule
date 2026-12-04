package com.example.timecapsule.data.push

import com.example.timecapsule.data.session.StorageSession
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties
import java.util.UUID

/** Private, non-backed-up installation state. Firebase credentials and tokens stay in their SDKs. */
internal class PushInstallationState(private val file: File) {
    /** A pending registration may be retried with its original ID, but cannot authorize display. */
    data class Record(
        val installation: String,
        val uid: String? = null,
        val bindingId: String? = null,
        val confirmed: Boolean = false,
        val rotateToken: Boolean = true
    )

    /** Reads one complete record, including a rotation obligation left by offline logout. */
    fun read(): Record? = synchronized(StorageSession.lock) {
        if (!file.exists()) return@synchronized null
        val values = Properties().apply { file.inputStream().use { load(it) } }
        Record(
            UUID.fromString(values.getProperty("installation")).toString(),
            values.getProperty("uid"),
            values.getProperty("bindingId")?.let { UUID.fromString(it).toString() },
            values.getProperty("confirmed").toBooleanStrict(),
            values.getProperty("rotateToken").toBooleanStrict()
        )
    }

    /** Initializes on the first registration, rotating any legacy token with unknown ownership. */
    fun ensure(): Record = synchronized(StorageSession.lock) {
        read() ?: save(Record(UUID.randomUUID().toString()))
    }

    /** Replaces the complete state atomically before its associated remote operation can begin. */
    fun save(record: Record): Record = synchronized(StorageSession.lock) {
        val values = Properties().apply {
            setProperty("installation", record.installation)
            record.uid?.let { setProperty("uid", it) }
            record.bindingId?.let { setProperty("bindingId", it) }
            setProperty("confirmed", record.confirmed.toString())
            setProperty("rotateToken", record.rotateToken.toString())
        }
        val temp = File(file.parentFile, file.name + ".tmp")
        try {
            temp.outputStream().use { output ->
                values.store(output, null)
                output.fd.sync()
            }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE)
        } finally {
            temp.delete()
        }
        record
    }

    /** Removes the old login binding and requires successful FCM token revocation before reuse. */
    fun retire(uid: String) = synchronized(StorageSession.lock) {
        val state = read()
        if (state?.uid == uid) save(Record(state.installation))
        Unit
    }
}
