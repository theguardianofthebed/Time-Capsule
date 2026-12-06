package com.example.timecapsule

import android.app.Application
import android.content.Context
import com.example.timecapsule.config.FirebaseConfig
import com.example.timecapsule.data.DefaultCapsuleRepository
import com.example.timecapsule.data.adapter.DefaultAuthAdapter
import com.example.timecapsule.data.adapter.DefaultFirestoreAdapter
import com.example.timecapsule.data.adapter.DefaultLocalRetentionAdapter
import com.example.timecapsule.data.adapter.DefaultLocationAdapter
import com.example.timecapsule.data.adapter.DefaultStorageAdapter
import com.example.timecapsule.data.adapter.FirestoreCapsulePublication
import com.example.timecapsule.data.adapter.LocalRetentionAdapter
import com.example.timecapsule.data.cleanup.AccountCleanupOrchestrator
import com.example.timecapsule.data.di.AppDependencyContainer
import com.example.timecapsule.data.media.AndroidOriginalImageProbe
import com.example.timecapsule.data.media.OriginalPhotoStore
import com.example.timecapsule.data.media.OriginalPhotoUploads
import com.example.timecapsule.data.media.PhotoDraftJournal
import com.example.timecapsule.data.notification.DefaultNotificationAdapter
import com.example.timecapsule.data.notification.NotificationAttemptStore
import com.example.timecapsule.data.notification.UnlockNotificationCoordinator
import com.example.timecapsule.data.publication.CapsulePublicationCoordinator
import com.example.timecapsule.data.publication.FrozenOperationJournal
import com.example.timecapsule.data.publication.OriginalPublicationMedia
import com.example.timecapsule.data.publication.PrivatePublicationDrafts
import com.example.timecapsule.data.push.PushReminderRuntime
import com.example.timecapsule.data.recovery.ForegroundRecoveryCoordinator
import com.example.timecapsule.data.session.DefaultSessionTracker
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.storage.FirebaseStorage
import java.io.File

/**
 * Application class for TimeCapsule holding process-wide application dependencies.
 * Ensures a single shared [AppDependencyContainer], [DefaultSessionTracker], and [ForegroundRecoveryCoordinator]
 * survive Activity configuration changes (device rotation) without creating duplicate singletons or session drift.
 */
class TimeCapsuleApplication : Application() {

    @Volatile
    var container: AppDependencyContainer? = null
        private set
    @Volatile
    var pushReminders: PushReminderRuntime? = null
        private set

    override fun onCreate() {
        super.onCreate()
        initializeFirebaseAndContainer()
    }

    /**
     * Initializes Firebase configuration and creates the process-wide [AppDependencyContainer].
     *
     * Ordering & Safety Rules:
     * 1. In DEBUG builds: Connects Auth, Firestore, and Storage to local emulators BEFORE instantiating Firebase SDK singletons.
     * 2. In RELEASE builds: Verifies default FirebaseApp availability before accessing services.
     * 3. Applies [com.example.timecapsule.data.adapter.FirestoreCachePolicy.applyMemoryOnlyCache] via [FirebaseConfig.getMemoryOnlyFirestore].
     * 4. Returns true on success; if Firebase initialization fails, leaves [container] null and fails closed without crashing.
     */
    @Synchronized
    fun initializeFirebaseAndContainer(context: Context? = null): Boolean {
        if (container != null) {
            return true
        }

        val targetContext = context ?: try { applicationContext } catch (_: Exception) { null }
        if (targetContext == null) {
            container = null
            return false
        }

        val isDebug = BuildConfig.DEBUG
        if (isDebug && !BuildConfig.CLOUD_PUSH_ENABLED) {
            val emulatorInitialized = FirebaseConfig.setupDebugEmulatorConnection(targetContext, true)
            if (!emulatorInitialized) {
                container = null
                return false
            }
        } else {
            if (!FirebaseConfig.isFirebaseAvailable(targetContext) ||
                (BuildConfig.CLOUD_PUSH_ENABLED && !FirebaseConfig.isApprovedPushProject(BuildConfig.APPROVED_PUSH_PROJECT_ID))
            ) {
                container = null
                return false
            }
        }

        val created = try {
            createContainer(targetContext)
        } catch (_: Exception) {
            return false
        }
        installContainer(created) {
            if (BuildConfig.CLOUD_PUSH_ENABLED) {
                PushReminderRuntime(
                    targetContext, created.sessionTracker,
                    created.accountSessionManager::restoreSessionIfAuthenticated
                )
            } else null
        }
        return true
    }

    /** Publishes the verified core dependencies even when optional messaging cannot start. */
    internal fun installContainer(created: AppDependencyContainer, createPush: () -> PushReminderRuntime?) {
        pushReminders = try {
            createPush()
        } catch (_: Exception) {
            null
        }
        container = created
    }

    /** Creates the process-wide [AppDependencyContainer] with application context dependencies. */
    private fun createContainer(context: Context): AppDependencyContainer {
        val sessionTracker = DefaultSessionTracker()
        val authAdapter = DefaultAuthAdapter()
        val storageAdapter = DefaultStorageAdapter(
            FirebaseStorage.getInstance(),
            FirebaseFirestore.getInstance(),
            FirebaseAuth.getInstance()
        )
        val firestoreAdapter = DefaultFirestoreAdapter({ context }, storageAdapter)

        val noBackupDir = context.noBackupFilesDir ?: File(context.filesDir, "no_backup")

        val notificationAdapter = DefaultNotificationAdapter(context)
        val notificationAttemptStore = NotificationAttemptStore(File(noBackupDir, "notification-attempts.json"))
        val unlockNotificationCoordinator = UnlockNotificationCoordinator(
            notificationAdapter = notificationAdapter,
            attemptStore = notificationAttemptStore,
            sessionTracker = sessionTracker
        )

        val retentionAdapter = DefaultLocalRetentionAdapter(
            root = File(noBackupDir, "retained-content"),
            session = sessionTracker::currentSession
        )
        val operationJournal = FrozenOperationJournal(
            root = File(noBackupDir, "capsule-operations")
        )
        val originalPhotoStore = OriginalPhotoStore(
            root = File(noBackupDir, "original-photos"),
            probe = AndroidOriginalImageProbe()
        )
        val photoDraftJournal = PhotoDraftJournal(
            root = File(noBackupDir, "photo-drafts")
        )

        val cameraStagingDir = File(context.cacheDir, "camera_staging")

        val accountCleanupOrchestrator = AccountCleanupOrchestrator(
            clearPushReminders = { uid ->
                val runtime = pushReminders
                if (runtime != null) runtime.clearAccount(uid)
                else PushReminderRuntime.clearLocalAccount(context, uid)
            },
            beforeSdkSignOut = { uid -> pushReminders?.beforeSdkSignOut(uid) },
            retentionAdapter = retentionAdapter,
            journal = operationJournal,
            originalPhotoStore = originalPhotoStore,
            photoDraftJournal = photoDraftJournal,
            unlockNotificationCoordinator = unlockNotificationCoordinator,
            noBackupDir = noBackupDir,
            frozenPhotosDir = File(noBackupDir, "frozen-photos"),
            cameraStagingDir = cameraStagingDir,
            cameraContext = context.applicationContext
        )

        val accountSessionManager = accountCleanupOrchestrator.sessionManager(authAdapter, firestoreAdapter, sessionTracker)

        val photoUploads = OriginalPhotoUploads(
            originalPhotoStore,
            File(noBackupDir, "frozen-photos"),
            storageAdapter,
            sessionTracker::currentSession
        )
        val locationAdapter = DefaultLocationAdapter(context)

        val publication = firestoreAdapter.firestoreInstance()?.let { firestore ->
            CapsulePublicationCoordinator(
                journal = operationJournal,
                backend = FirestoreCapsulePublication(firestore, FirebaseAuth.getInstance()),
                media = OriginalPublicationMedia(photoUploads),
                session = sessionTracker::currentSession,
                senderDisplayName = authAdapter::activeDisplayName,
                drafts = PrivatePublicationDrafts(
                    originalPhotoStore,
                    photoDraftJournal
                )
            )
        }

        val repository = DefaultCapsuleRepository(
            sessionTracker = sessionTracker,
            authAdapter = authAdapter,
            firestoreAdapter = firestoreAdapter,
            publicationCoordinator = publication,
            locationAdapter = locationAdapter,
            retentionAdapter = retentionAdapter
        )

        val recoveryCoordinator = ForegroundRecoveryCoordinator(
            repository = repository,
            sessionTracker = sessionTracker,
            unlockNotificationCoordinator = unlockNotificationCoordinator
        )

        return AppDependencyContainer(
            sessionTracker = sessionTracker,
            authAdapter = authAdapter,
            firestoreAdapter = firestoreAdapter,
            storageAdapter = storageAdapter,
            locationAdapter = locationAdapter,
            retentionAdapter = retentionAdapter,
            repository = repository,
            accountSessionManager = accountSessionManager,
            photoUploads = photoUploads,
            recoveryCoordinator = recoveryCoordinator,
            notificationAdapter = notificationAdapter,
            notificationAttemptStore = notificationAttemptStore,
            unlockNotificationCoordinator = unlockNotificationCoordinator
        )
    }

    /** Allows injecting a custom test container for deterministic instrumentation tests. */
    fun setContainerForTesting(testContainer: AppDependencyContainer) {
        container = testContainer
    }
}
