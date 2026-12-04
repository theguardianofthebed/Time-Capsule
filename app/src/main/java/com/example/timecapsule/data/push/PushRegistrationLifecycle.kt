package com.example.timecapsule.data.push

import com.example.timecapsule.data.session.SessionTracker
import com.example.timecapsule.data.session.StorageSession
import com.example.timecapsule.domain.session.SessionSnapshot
import java.util.UUID
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** Firebase operations whose actual ordering must agree with local login retirement. */
internal interface PushRegistrationTransport {
    /** Reads the SDK identity, which can change before a session observer resumes. */
    fun uid(): String?
    /** Revokes an installation token before another login can use this device for reminders. */
    suspend fun revokeToken()
    /** Obtains the current token after any pending revocation succeeds. */
    suspend fun token(): String
    /** Enqueues the write synchronously under the identity lock; the caller awaits it outside. */
    fun register(uid: String, installation: String, bindingId: String, token: String): Deferred<Void?>
    /** Enqueues deletion while the previous owner's Firebase credentials are still active. */
    fun unregister(uid: String, installation: String): Deferred<Void?>
}

/** Serializes token rotation and registration while keeping network waits outside the identity lock. */
internal class PushRegistrationLifecycle(
    private val sessions: SessionTracker,
    private val state: PushInstallationState,
    private val transport: PushRegistrationTransport,
    private val permitted: () -> Boolean
) {
    private val uploads = Mutex()

    /** Binds the surviving durable ID only to the currently authenticated, restored session. */
    fun currentBinding(): PushRegistrationBinding? = synchronized(StorageSession.lock) {
        val session = sessions.currentSession()
        val record = state.read() ?: return@synchronized null
        if (!record.confirmed || record.uid != session.uid || !current(session)) return@synchronized null
        record.bindingId?.let { PushRegistrationBinding(session, it) }
    }

    /** Retires locally first; gives online deletion a short chance before an offline sign-out proceeds. */
    suspend fun beforeSignOut(uid: String, expected: SessionSnapshot? = null) {
        val deletion = synchronized(StorageSession.lock) {
            if (expected != null && !current(expected)) return
            val record = state.read() ?: return
            if (record.uid != uid || transport.uid() != uid) return
            state.retire(uid)
            transport.unregister(uid, record.installation)
        }
        withTimeoutOrNull(2_000) { deletion.await() }
    }

    /** Rechecks the exact local login whenever an asynchronous Firebase operation completes. */
    suspend fun refresh() = uploads.withLock {
        val session = sessions.currentSession()
        val uid = session.uid
        val record = synchronized(StorageSession.lock) {
            if (uid == null) state.read() else {
                if (!current(session)) return@withLock
                val saved = state.ensure()
                if (saved.uid != null && saved.uid != uid) state.retire(saved.uid)
                state.read()
            }
        } ?: return@withLock

        if (uid != null && !permitted()) {
            beforeSignOut(uid, session)
        }
        val pending = state.read() ?: return@withLock
        if (pending.rotateToken) {
            transport.revokeToken()
            synchronized(StorageSession.lock) {
                if (state.read() != pending) return@withLock
                state.save(pending.copy(rotateToken = false))
            }
        }
        if (uid == null || !permitted()) return@withLock
        val token = transport.token()
        val (candidate, acknowledgement) = synchronized(StorageSession.lock) {
            if (!current(session) || !permitted()) return@withLock
            val saved = state.read() ?: return@withLock
            if (saved.rotateToken || saved.installation != record.installation) return@withLock
            val candidate = if (saved.uid == uid && saved.bindingId != null) saved else {
                state.save(saved.copy(uid = uid, bindingId = UUID.randomUUID().toString(), confirmed = false))
            }
            candidate to transport.register(uid, candidate.installation, requireNotNull(candidate.bindingId), token)
        }
        // Firestore can queue a write indefinitely offline. The same binding is safe to retry.
        val confirmed = withTimeoutOrNull(10_000) {
            acknowledgement.await()
            true
        } == true
        synchronized(StorageSession.lock) {
            if (confirmed && current(session) && state.read() == candidate && !candidate.confirmed) {
                state.save(candidate.copy(confirmed = true))
            }
        }
    }

    /** Requires the Firebase identity as well as the tracker's exact generation. */
    private fun current(session: SessionSnapshot): Boolean =
        session.isAuthenticated && sessions.isSessionValid(session) && transport.uid() == session.uid
}
