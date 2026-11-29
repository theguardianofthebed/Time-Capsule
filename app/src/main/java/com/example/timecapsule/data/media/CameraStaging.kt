package com.example.timecapsule.data.media

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import com.example.timecapsule.data.session.StorageSession
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred

/** Only lives in this process. The next foreground sweep treats files from a dead process as abandoned. */
internal object CameraStaging {
    const val FLAGS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    private val active = mutableMapOf<File, Lease>()

    /** A lease owns one external output and keeps it readable until the importer finishes. */
    class Lease(val context: Context, val uid: String, val file: File, val uri: Uri) {
        var reading = false
        val finished = CompletableDeferred<Unit>()
    }

    var uriResolver: (Context, String, File) -> Uri = { context, authority, file ->
        try {
            FileProvider.getUriForFile(context, authority, file)
        } catch (_: Exception) {
            Uri.parse("content://$authority/${file.name}")
        }
    }

    /** Uses the same generation lock as account transitions when creating the private output. */
    fun create(context: Context, uid: String, session: StorageSession, id: String): Lease =
        synchronized(StorageSession.lock) {
            session.requireOwner(uid)
            val app = context.applicationContext
            val directory = File(app.cacheDir, "camera_staging")
            if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create camera directory.")
            val file = File(directory, "camera_$id.jpg")
            val uri = uriResolver(app, "${app.packageName}.camera.fileprovider", file)
            if (!file.createNewFile()) throw IOException("Cannot create camera output.")
            Lease(app, uid, file, uri).also { active[file] = it }
        }

    /** Revoke the external writer before the private reader starts; consume each lease at most once. */
    fun beginRead(lease: Lease): Boolean = synchronized(StorageSession.lock) {
        if (active[lease.file] !== lease || lease.reading) return@synchronized false
        lease.context.revokeUriPermission(lease.uri, FLAGS)
        lease.reading = true
        true
    }

    /** Invalidation cannot delete a source underneath an importer. Its finally block releases that lease. */
    fun release(lease: Lease, readerFinished: Boolean = false): Boolean = synchronized(StorageSession.lock) {
        if (active[lease.file] !== lease || (lease.reading && !readerFinished)) return@synchronized false
        var revoked = false
        var deleted = false
        try {
            lease.context.revokeUriPermission(lease.uri, FLAGS)
            revoked = true
        } catch (_: Exception) {
            // Revocation failed; keep lease so sweep or next attempt can retry
        }
        try {
            if (lease.file.exists()) {
                deleted = lease.file.delete() || !lease.file.exists()
            } else {
                deleted = true
            }
        } catch (_: Exception) {
            // Deletion failed
        }
        if (revoked && deleted) {
            active.remove(lease.file)
            lease.finished.complete(Unit)
            true
        } else {
            false
        }
    }

    /** Reclaims only camera files. Account retirement waits for its outstanding readers before succeeding. */
    suspend fun sweep(directory: File, context: Context?, retiredUid: String? = null) {
        val readers = synchronized(StorageSession.lock) {
            if (!directory.exists()) return@synchronized emptyList<CompletableDeferred<Unit>>()
            val files = directory.listFiles() ?: throw IOException("Cannot enumerate camera staging.")
            val waiting = mutableListOf<CompletableDeferred<Unit>>()
            for (file in files) {
                val lease = active[file]
                if (lease != null) {
                    if (retiredUid == null) continue
                    if (lease.uid != retiredUid) continue
                    if (lease.reading) {
                        waiting += lease.finished
                        continue
                    }
                    val released = release(lease, readerFinished = true)
                    if (!released) {
                        throw IOException("Failed to release camera staging file: ${file.name}")
                    }
                } else {
                    if (context != null && file.isFile) {
                        try {
                            val uri = uriResolver(context, "${context.packageName}.camera.fileprovider", file)
                            context.revokeUriPermission(uri, FLAGS)
                        } catch (e: Exception) {
                            throw IOException("Failed to revoke URI permission for orphan camera file: ${file.name}", e)
                        }
                    }
                    if (file.exists() && !file.delete()) {
                        throw IOException("Failed to remove orphan camera file: ${file.name}")
                    }
                }
            }
            waiting
        }
        if (readers.isNotEmpty()) {
            readers.forEach { it.await() }
            sweep(directory, context, retiredUid)
        }
    }
}
