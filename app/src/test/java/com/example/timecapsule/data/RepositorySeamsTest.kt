package com.example.timecapsule.data

import com.example.timecapsule.TimeCapsuleApplication
import com.example.timecapsule.data.adapter.AuthAdapter
import com.example.timecapsule.data.adapter.FirestoreAdapter
import com.example.timecapsule.data.adapter.LocalRetentionAdapter
import com.example.timecapsule.data.adapter.LocationAdapter
import com.example.timecapsule.data.adapter.RetainedContent
import com.example.timecapsule.data.adapter.StorageAdapter
import com.example.timecapsule.domain.model.OriginalPhotoFormat
import com.example.timecapsule.data.di.AppDependencyContainer
import com.example.timecapsule.data.session.DefaultSessionTracker
import com.example.timecapsule.domain.model.Availability
import com.example.timecapsule.domain.model.CapsuleDraft
import com.example.timecapsule.domain.model.CapsuleListsSnapshot
import com.example.timecapsule.domain.model.CapsuleLock
import com.example.timecapsule.domain.model.ForegroundLocationSample
import com.example.timecapsule.domain.model.LocationSampleResult
import com.example.timecapsule.domain.model.LocationSampleStatus
import com.example.timecapsule.domain.model.LocationTarget
import com.example.timecapsule.domain.model.LockMode
import com.example.timecapsule.domain.model.ProtectedCapsuleContent
import com.example.timecapsule.domain.model.RecipientProfile
import com.example.timecapsule.domain.model.SendStatus
import com.example.timecapsule.domain.model.SpotifyTrack
import com.example.timecapsule.domain.result.OperationResult
import com.example.timecapsule.domain.session.SessionSnapshot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * Fake implementation of [CapsuleRepository] exercising typed results and adapter seams
 * without connecting to external cloud services or network endpoints.
 */
class FakeCapsuleRepository(
    private val sessionTracker: DefaultSessionTracker,
) : CapsuleRepository {

    override fun session(): SessionSnapshot = sessionTracker.currentSession()

    override suspend fun getRecipient(uid: String): OperationResult<RecipientProfile> {
        if (!session().isAuthenticated) return OperationResult.Denied("Unauthenticated session")
        if (uid == "nonexistent") return OperationResult.Invalid("Recipient not found")
        return OperationResult.Success(RecipientProfile(uid, "User $uid"))
    }

    override suspend fun publish(frozenOperation: CapsuleDraft): OperationResult<String> {
        val current = session()
        if (!current.isAuthenticated) return OperationResult.Denied("Unauthenticated session")
        if (!frozenOperation.hasAnyContent()) return OperationResult.Invalid("Empty draft content")
        return OperationResult.Success(frozenOperation.capsuleId)
    }

    override suspend fun reconcile(capsuleId: String): OperationResult<SendStatus> {
        if (!session().isAuthenticated) return OperationResult.Denied("Unauthenticated session")
        return OperationResult.Success(SendStatus.SENT)
    }

    override suspend fun lists(uid: String): OperationResult<CapsuleListsSnapshot> {
        val current = session()
        if (!current.isAuthenticated) return OperationResult.Denied("Unauthenticated session")
        if (current.uid != uid) return OperationResult.Denied("Cross-account list access denied")
        return OperationResult.Success(CapsuleListsSnapshot(emptyList(), emptyList()))
    }

    override suspend fun verifyUnlock(capsuleId: String): OperationResult<Availability> {
        if (!session().isAuthenticated) return OperationResult.Denied("Unauthenticated session")
        return OperationResult.Success(Availability.LOCKED)
    }

    override suspend fun readContent(capsuleId: String): OperationResult<ProtectedCapsuleContent> {
        if (!session().isAuthenticated) return OperationResult.Denied("Unauthenticated session")
        return OperationResult.Denied("Unlock authorization required before reading content")
    }
}

/**
 * Fake adapters for manual container dependency injection testing.
 */
class FakeAuthAdapter(private val tracker: DefaultSessionTracker) : AuthAdapter {
    override fun activeUid(): String? = tracker.currentSession().uid
    override fun activeEmail(): String? = "test@example.com"
    override fun activeDisplayName(): String? = "Test User"

    override suspend fun signIn(email: String, password: String): OperationResult<String> {
        tracker.startSession("fake-uid-123")
        return OperationResult.Success("fake-uid-123")
    }

    override suspend fun signUp(
        email: String,
        password: String,
        displayName: String
    ): OperationResult<String> {
        tracker.startSession("fake-uid-123")
        return OperationResult.Success("fake-uid-123")
    }

    override suspend fun updateDisplayName(displayName: String): OperationResult<Unit> {
        return OperationResult.Success(Unit)
    }

    override fun signOut() = tracker.clearSession()
}

class FakeFirestoreAdapter : FirestoreAdapter {
    override fun isAvailable(): Boolean = true
    override fun firestoreInstance(): com.google.firebase.firestore.FirebaseFirestore? = null

    override suspend fun getRecipientProfile(uid: String): OperationResult<RecipientProfile> {
        if (uid == "nonexistent") return OperationResult.Invalid("Recipient not found")
        return OperationResult.Success(RecipientProfile(uid, "User $uid"))
    }

    override suspend fun saveRecipientProfile(profile: RecipientProfile): OperationResult<Unit> {
        return OperationResult.Success(Unit)
    }
}

class FakeStorageAdapter : StorageAdapter {
    override fun isAvailable(): Boolean = true
}

class FakeLocationAdapter(
    var fineGranted: Boolean = true,
    var mockResult: LocationSampleResult = LocationSampleResult(
        status = LocationSampleStatus.SUCCESS,
        sample = ForegroundLocationSample(
            latitude = 37.5665,
            longitude = 126.9780,
            elapsedRealtimeNanos = 1_000_000_000L,
            horizontalAccuracyMeters = 10f
        )
    )
) : LocationAdapter {
    override fun isLocationAvailable(): Boolean = true
    override fun isFineLocationGranted(): Boolean = fineGranted
    override suspend fun getCurrentLocation(): LocationSampleResult = mockResult
}

class FakeLocalRetentionAdapter : LocalRetentionAdapter {
    private val memoryStore = mutableMapOf<String, RetainedContent>()

    override suspend fun saveRetainedContent(
        targetSession: SessionSnapshot,
        capsuleId: String,
        verifiedUnlockedAt: Instant,
        text: String?,
        photoBytes: ByteArray?,
        photoFormat: OriginalPhotoFormat?,
        title: String?,
        lockMode: LockMode?,
        senderUid: String?,
        recipientUid: String?,
        senderDisplayName: String?,
        recipientDisplayName: String?,
        createdAt: Instant?,
        unlockAt: Instant?,
        creationZone: String?,
        location: LocationTarget?,
        spotifyTrack: SpotifyTrack?
    ): OperationResult<Unit> {
        val uid = targetSession.uid ?: ""
        val key = "$uid:$capsuleId"
        memoryStore[key] = RetainedContent(
            uid = uid,
            capsuleId = capsuleId,
            text = text,
            photoBytes = photoBytes,
            photoFormat = photoFormat,
            verifiedUnlockedAt = verifiedUnlockedAt,
            spotifyTrack = spotifyTrack
        )
        return OperationResult.Success(Unit)
    }

    override suspend fun readRetainedContent(
        targetSession: SessionSnapshot,
        capsuleId: String
    ): OperationResult<RetainedContent> {
        val uid = targetSession.uid ?: ""
        val key = "$uid:$capsuleId"
        val content = memoryStore[key]
        return if (content != null && content.uid == uid) {
            OperationResult.Success(content)
        } else {
            OperationResult.Denied("No retained content for $capsuleId")
        }
    }

    override suspend fun clearAccountData(uid: String) {
        val keysToRemove = memoryStore.keys.filter { it.startsWith("$uid:") }
        for (k in keysToRemove) {
            memoryStore.remove(k)
        }
    }

    override suspend fun clearAllData() {
        memoryStore.clear()
    }
}

/**
 * Unit tests for repository seams and manual dependency container injection.
 */
class RepositorySeamsTest {

    private val sessionTracker = DefaultSessionTracker()
    private val repository = FakeCapsuleRepository(sessionTracker)
    private val authAdapter = FakeAuthAdapter(sessionTracker)
    private val firestoreAdapter = FakeFirestoreAdapter()
    private val accountSessionManager = AccountSessionManager(authAdapter, firestoreAdapter, sessionTracker)

    private val container = AppDependencyContainer(
        sessionTracker = sessionTracker,
        authAdapter = authAdapter,
        firestoreAdapter = firestoreAdapter,
        storageAdapter = FakeStorageAdapter(),
        locationAdapter = FakeLocationAdapter(),
        retentionAdapter = FakeLocalRetentionAdapter(),
        repository = repository,
        accountSessionManager = accountSessionManager
    )

    /** An unavailable messaging SDK must leave the same core container available to activities. */
    @Test fun pushStartupFailurePreservesCoreContainer() {
        val app = TimeCapsuleApplication()
        app.installContainer(container) { throw IllegalStateException("Messaging unavailable") }

        assertNull(app.pushReminders)
        assertSame(container, app.container)
        assertTrue(app.initializeFirebaseAndContainer())
    }

    @Test
    fun unauthenticatedOperationsReturnDenied() = runBlocking {
        sessionTracker.clearSession()

        val recipientRes = container.repository.getRecipient("user-b")
        assertTrue(recipientRes is OperationResult.Denied)

        val listsRes = container.repository.lists("user-a")
        assertTrue(listsRes is OperationResult.Denied)
    }

    @Test
    fun authenticatedOperationsSucceedWithTypedResults() = runBlocking {
        sessionTracker.startSession("user-a")

        val recipientRes = container.repository.getRecipient("user-b")
        assertTrue(recipientRes is OperationResult.Success)
        assertEquals("User user-b", (recipientRes as OperationResult.Success).data.displayName)

        val listsRes = container.repository.lists("user-a")
        assertTrue(listsRes is OperationResult.Success)

        val draft = CapsuleDraft(
            capsuleId = "capsule-1",
            recipientUid = "user-b",
            text = "Hello TimeCapsule",
            localPhotoUri = null,
            lock = CapsuleLock(LockMode.TIME, unlockAt = Instant.now())
        )
        val publishRes = container.repository.publish(draft)
        assertTrue(publishRes is OperationResult.Success)
        assertEquals("capsule-1", (publishRes as OperationResult.Success).data)
    }

    @Test
    fun crossAccountListRequestIsDenied() = runBlocking {
        sessionTracker.startSession("user-a")

        val res = container.repository.lists("user-b")
        assertTrue(res is OperationResult.Denied)
    }
}
