package com.example.timecapsule.data.push

import android.content.Context
import com.example.timecapsule.data.session.SessionTracker
import com.example.timecapsule.data.session.StorageSession
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.messaging.FirebaseMessaging
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CancellationException

/** Binds device delivery to the active session and the user's Android notification settings. */
class PushReminderRuntime(context: Context, private val sessions: SessionTracker) {
    private val app = context.applicationContext
    private val renderer = AndroidPushReminderRenderer(app)
    private val prefs = app.getSharedPreferences("push-reminder-installation", Context.MODE_PRIVATE)
    private val installation = prefs.getString("id", null) ?: UUID.randomUUID().toString().also {
        prefs.edit().putString("id", it).commit()
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val uploads = Mutex()
    private var binding: PushRegistrationBinding? = null
    private val receipts = PrivatePushReceiptStore(File(app.noBackupFilesDir, "push-receipts"))
    private val coordinator = PushReminderCoordinator(sessions, { binding },
        receipts, renderer)

    /** Retires local notification state as part of the account cleanup transaction. */
    fun clearAccount(uid: String) = synchronized(StorageSession.lock) {
        if (binding?.session?.uid == uid) binding = null
        renderer.cancelAccountReminders(uid)
        receipts.clearAccount(uid)
    }

    init {
        scope.launch {
            sessions.observeSession().collectLatest { session ->
                synchronized(StorageSession.lock) {
                    val previous = binding
                    if (previous != null && previous.session != session) {
                        binding = null
                        previous.session.uid?.let(renderer::cancelAccountReminders)
                    }
                }
                register()
            }
        }
    }

    /** Refreshes token and permission data on foreground return or token rotation. */
    fun refresh() { scope.launch { register() } }

    /** The coordinator rejects messages whose exact active registration cannot be proven. */
    fun receive(data: Map<String, String>) { coordinator.handle(data) }

    /** Uploads one owner-scoped registration and rechecks the session before enabling display. */
    private suspend fun register() = uploads.withLock {
        val session = sessions.currentSession()
        val uid = session.uid ?: return@withLock
        val auth = FirebaseAuth.getInstance()
        if (auth.currentUser?.uid != uid) return@withLock
        val devices = FirebaseFirestore.getInstance().collection("pushRegistrations")
            .document(uid).collection("devices")
        val device = devices.document(installation)
        try {
            if (!renderer.isPermitted()) {
                synchronized(StorageSession.lock) { if (binding?.session == session) binding = null }
                device.delete().await()
                return@withLock
            }
            val token = FirebaseMessaging.getInstance().token.await()
            val candidate = synchronized(StorageSession.lock) {
                if (!sessions.isSessionValid(session)) return@withLock
                binding?.takeIf { it.session == session }
                    ?: PushRegistrationBinding(session, UUID.randomUUID().toString())
            }
            device.set(mapOf("accountUid" to uid, "bindingId" to candidate.bindingId,
                "token" to token, "enabled" to true, "updatedAt" to FieldValue.serverTimestamp())).await()
            synchronized(StorageSession.lock) {
                if (sessions.isSessionValid(session) && auth.currentUser?.uid == uid) binding = candidate
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Keep the normal app flow available. The next foreground refresh can retry.
        }
    }
}
