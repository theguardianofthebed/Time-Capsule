package com.example.timecapsule.data.media

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import com.example.timecapsule.data.session.StorageSession
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred

/** Tracks live outputs and unfinished cleanup in this process. Disk orphans are swept on foreground entry. */
internal object CameraStaging {
    const val FLAGS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    private val leases = mutableMapOf<File, Lease>()

    /** A reader, grant and file have separate lifetimes. All mutable fields use the storage-session lock. */
    class Lease(val context: Context, val uid: String, val file: File, val uri: Uri, val session: StorageSession) {
        var retired = false
        var reader: CompletableDeferred<Unit>? = null
        var needsFinalRevoke = true
    }

    /** Claims only a real FileProvider output under the current account generation. */
    fun create(context: Context, uid: String, session: StorageSession, id: String): Lease =
        synchronized(StorageSession.lock) {
            session.requireOwner(uid)
            val app = context.applicationContext
            val directory = File(app.cacheDir, "camera_staging")
            if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create camera directory.")
            val file = File(directory, "camera_$id.jpg")
            val uri = FileProvider.getUriForFile(app, "${app.packageName}.camera.fileprovider", file)
            if (!file.createNewFile()) throw IOException("Cannot create camera output.")
            Lease(app, uid, file, uri, session).also { leases[file] = it }
        }

    /** Revokes the external writer before admitting the single private reader. */
    fun beginRead(lease: Lease): Boolean = synchronized(StorageSession.lock) {
        if (leases[lease.file] !== lease || lease.retired || lease.reader != null) return@synchronized false
        lease.context.revokeUriPermission(lease.uri, FLAGS)
        lease.reader = CompletableDeferred()
        true
    }

    /** Prevent any later protected write using this operation's handle. An existing reader may still finish. */
    private fun retire(lease: Lease) {
        lease.session.invalidate()
        lease.retired = true
    }

    /** Remove the lease only after revocation and deletion both succeeded, even if the path was already absent. */
    private fun cleanRetired(lease: Lease) {
        if (lease.needsFinalRevoke) {
            try {
                lease.context.revokeUriPermission(lease.uri, FLAGS)
            } catch (error: RuntimeException) {
                throw IOException("Cannot revoke camera output access.", error)
            }
            lease.needsFinalRevoke = false
        }
        Files.deleteIfExists(lease.file.toPath())
        leases.remove(lease.file)
    }

    /** Detach immediately; a failed final revoke or unlink stays in the map for a checked sweep. */
    fun release(lease: Lease, readerFinished: Boolean = false) = synchronized(StorageSession.lock) {
        if (leases[lease.file] !== lease) return@synchronized
        retire(lease)
        if (readerFinished) {
            val reader = lease.reader
            lease.reader = null
            reader?.complete(Unit)
        }
        if (lease.reader == null) {
            try {
                cleanRetired(lease)
            } catch (_: SecurityException) {
                // Android denied access to the file. Keep the lease for the next checked sweep.
            } catch (_: IOException) {
                // Keep the pending grant or unlink until a foreground or account sweep succeeds.
            }
        }
    }

    /** Check in-memory obligations independently of disk enumeration. Account retirement also joins its readers. */
    suspend fun sweep(directory: File, context: Context?, retiredUid: String? = null) {
        do {
            val readers = synchronized(StorageSession.lock) {
                val waiting = mutableListOf<CompletableDeferred<Unit>>()
                for (lease in leases.values.filter { it.file.parentFile == directory }) {
                    if (retiredUid != null) {
                        if (lease.uid != retiredUid) continue
                        retire(lease)
                    }
                    if (!lease.retired) continue
                    val reader = lease.reader
                    if (reader == null) cleanRetired(lease)
                    else if (retiredUid != null) waiting += reader
                }
                if (directory.exists()) {
                    val files = directory.listFiles() ?: throw IOException("Cannot enumerate camera staging.")
                    for (file in files) {
                        if (file in leases) continue
                        if (context != null && file.isFile) {
                            try {
                                val uri = FileProvider.getUriForFile(context, "${context.packageName}.camera.fileprovider", file)
                                context.revokeUriPermission(uri, FLAGS)
                            } catch (error: RuntimeException) {
                                throw IOException("Cannot revoke abandoned camera output access.", error)
                            }
                        }
                        Files.deleteIfExists(file.toPath())
                    }
                }
                waiting
            }
            readers.forEach { it.await() }
        } while (readers.isNotEmpty())
    }
}
