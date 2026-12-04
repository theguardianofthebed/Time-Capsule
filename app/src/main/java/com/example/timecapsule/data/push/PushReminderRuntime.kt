package com.example.timecapsule.data.push

import android.content.Context
import com.example.timecapsule.data.session.SessionTracker
import com.example.timecapsule.data.session.StorageSession
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.messaging.FirebaseMessaging
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.asDeferred
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

/** Binds generic FCM delivery to the restored app session and Android notification settings. */
class PushReminderRuntime(
    context: Context,
    sessions: SessionTracker,
    private val restoreSession: suspend () -> String?
) {
    private val app = context.applicationContext
    private val renderer = AndroidPushReminderRenderer(app)
    private val state = PushInstallationState(File(app.noBackupFilesDir, "push-installation.properties"))
    private val receipts = PrivatePushReceiptStore(File(app.noBackupFilesDir, "push-receipts"))
    private val registrations = PushRegistrationLifecycle(sessions, state, FirebasePushTransport(), renderer::isPermitted)
    private val coordinator = PushReminderCoordinator(sessions, registrations::currentBinding, receipts, renderer)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshes = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch {
            for (request in refreshes) {
                try {
                    registrations.refresh()
                } catch (_: CancellationException) {
                    // Firebase may cancel an individual task while the worker is still healthy.
                    currentCoroutineContext().ensureActive()
                } catch (_: Exception) {
                    // Offline revocation or registration remains retryable on the next wake-up.
                }
            }
        }
        scope.launch { sessions.observeSession().collect { refresh() } }
    }

    companion object {
        /** Honors an existing push installation even if this build could not start the optional runtime. */
        fun clearLocalAccount(context: Context, uid: String) = synchronized(StorageSession.lock) {
            val app = context.applicationContext
            val installation = File(app.noBackupFilesDir, "push-installation.properties")
            val receipts = File(app.noBackupFilesDir, "push-receipts")
            if (!installation.exists() && !receipts.exists()) return@synchronized
            PushInstallationState(installation).retire(uid)
            AndroidPushReminderRenderer(app).cancelAccountReminders(uid)
            PrivatePushReceiptStore(receipts).clearAccount(uid)
        }
    }

    /** Starts best-effort owner-authenticated deletion before the Firebase credentials are removed. */
    suspend fun beforeSdkSignOut(uid: String) = registrations.beforeSignOut(uid)

    /** Invalidates the exact binding and queues a retry for pending device-token retirement. */
    fun clearAccount(uid: String) {
        clearLocalAccount(app, uid)
        refresh()
    }

    /** Coalesces foreground, auth-transition and token-rotation events behind a single worker. */
    fun refresh() { refreshes.trySend(Unit) }

    /** Cold delivery follows normal account cleanup and auth restoration before reading a saved binding. */
    suspend fun receive(data: Map<String, String>) {
        try {
            val restored = withTimeoutOrNull(5_000) { restoreSession() }
            if (restored != null) coordinator.handle(data)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A failing restore cannot establish identity for a reminder.
        } finally {
            refresh()
        }
    }
}

/** Keeps Firebase SDK calls behind the production registration lifecycle's test boundary. */
private class FirebasePushTransport : PushRegistrationTransport {
    /** Returns the currently authenticated Firebase owner. */
    override fun uid(): String? = FirebaseAuth.getInstance().currentUser?.uid

    /** Invalidates the old token; auto-init is disabled so a signed-out app stays unregistered. */
    override suspend fun revokeToken() { FirebaseMessaging.getInstance().deleteToken().await() }

    /** Retrieves the token issued to this installation. */
    override suspend fun token(): String = FirebaseMessaging.getInstance().token.await()

    /** Stores only the routing data needed by the scheduled sender. */
    override fun register(uid: String, installation: String, bindingId: String, token: String) =
        device(uid, installation).set(mapOf("accountUid" to uid, "bindingId" to bindingId,
            "token" to token, "enabled" to true, "updatedAt" to FieldValue.serverTimestamp())).asDeferred()

    /** Deletes the former owner's device document while their credentials remain available. */
    override fun unregister(uid: String, installation: String) = device(uid, installation).delete().asDeferred()

    /** Uses the same private, owner-scoped path for registration and retirement. */
    private fun device(uid: String, installation: String) = FirebaseFirestore.getInstance()
        .collection("pushRegistrations").document(uid).collection("devices").document(installation)
}
