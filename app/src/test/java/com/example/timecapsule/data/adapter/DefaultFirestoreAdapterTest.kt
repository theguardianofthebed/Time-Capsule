package com.example.timecapsule.data.adapter

import com.example.timecapsule.domain.model.RecipientProfile
import com.example.timecapsule.domain.result.OperationResult
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.SnapshotMetadata
import com.google.firebase.firestore.Source
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.RealObject
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow

/** Supply raw SDK reads so the adapter decides whether a recipient is confirmed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [DefaultFirestoreAdapterTest.Read::class, DefaultFirestoreAdapterTest.Document::class,
    DefaultFirestoreAdapterTest.Metadata::class])
class DefaultFirestoreAdapterTest {
    companion object {
        private const val UID = "recipient-id"
        private var fields: Map<String, String>? = null
        private var pending = false
        private var cached = false
        private var failure: Exception? = null
        private val reads = mutableListOf<Pair<String, Source>>()
    }

    /** Reset the SDK response and request trace for every document scenario. */
    @Before fun reset() {
        fields = mapOf("uid" to UID, "displayName" to "Reader")
        pending = false
        cached = false
        failure = null
        reads.clear()
    }

    /** Keep the real SDK collection and document path, replacing only the network task. */
    @Implements(value = DocumentReference::class, isInAndroidSdk = false)
    class Read {
        @RealObject lateinit var reference: DocumentReference
        @Implementation fun get(source: Source): Task<DocumentSnapshot> {
            reads.add(reference.path to source)
            return failure?.let { Tasks.forException(it) }
                ?: Tasks.forResult(Shadow.newInstanceOf(DocumentSnapshot::class.java))
        }
    }

    /** Expose field values, document existence and SDK metadata separately. */
    @Implements(value = DocumentSnapshot::class, isInAndroidSdk = false)
    class Document {
        @Implementation fun exists() = fields != null
        @Implementation fun getString(field: String): String? = fields?.get(field)
        @Implementation fun getMetadata(): SnapshotMetadata = Shadow.newInstanceOf(SnapshotMetadata::class.java)
    }

    /** Local writes and cached reads are independent SDK metadata flags. */
    @Implements(value = SnapshotMetadata::class, isInAndroidSdk = false)
    class Metadata {
        @Implementation fun hasPendingWrites() = pending
        @Implementation fun isFromCache() = cached
    }

    /** Check the address and source of every read before inspecting the production result. */
    private fun lookup(): OperationResult<RecipientProfile> = runBlocking {
        reads.clear()
        val adapter = DefaultFirestoreAdapter(firestoreSupplier = { FirebaseFirestore.getInstance() })
        val result = adapter.getRecipientProfile(" $UID ")
        assertEquals(listOf("recipientDirectory/$UID" to Source.SERVER), reads)
        result
    }

    /** Return the display name and identity read from an authoritative document. */
    @Test fun validServerDocument() {
        assertEquals(OperationResult.Success(RecipientProfile(UID, "Reader")), lookup())
    }

    /** Only confirmed absence is a nonexistent recipient. */
    @Test fun confirmedMissingDocument() {
        fields = null
        assertEquals(OperationResult.Invalid("No recipient found with UID: $UID"), lookup())
    }

    /** An absent document from cache or with local writes cannot confirm nonexistence. */
    @Test fun unconfirmedAbsence() {
        fields = null
        cached = true
        val cachedAbsence = lookup()
        cached = false
        pending = true
        val expected = OperationResult.Unavailable("Profile snapshot is unconfirmed or cached.")
        assertEquals(listOf(expected, expected), listOf(cachedAbsence, lookup()))
    }

    /** An existing recipient still needs an authoritative read. */
    @Test fun pendingAndCachedExistingDocuments() {
        pending = true
        val pendingDocument = lookup()
        pending = false
        cached = true
        val expected = OperationResult.Unavailable("Profile snapshot is unconfirmed or cached.")
        assertEquals(listOf(expected, expected), listOf(pendingDocument, lookup()))
    }

    /** Reject incomplete identities and profiles for a different UID. */
    @Test fun missingOrMismatchedStoredUid() {
        val outcomes = listOf(null, "different-uid").map { stored ->
            fields = if (stored == null) mapOf("displayName" to "Reader")
                else mapOf("displayName" to "Reader", "uid" to stored)
            lookup()
        }
        val expected = OperationResult.Invalid("Profile document UID missing or mismatched.")
        assertEquals(listOf(expected, expected), outcomes)
    }

    /** A whitespace-only name is an incomplete recipient profile. */
    @Test fun blankDisplayName() {
        fields = mapOf("uid" to UID, "displayName" to "  ")
        assertEquals(OperationResult.Invalid("Profile display name is missing or blank."), lookup())
    }

    /** Preserve the difference between a retryable connection failure and a rejected read. */
    @Test fun networkFailureAndPermissionDenial() {
        failure = FirebaseNetworkException("Offline")
        val network = lookup()
        failure = FirebaseFirestoreException("Denied", FirebaseFirestoreException.Code.PERMISSION_DENIED)
        assertEquals(listOf(OperationResult.Unavailable("Network unavailable during Firestore operation."),
            OperationResult.Denied("Access denied. Check the signed-in account.")), listOf(network, lookup()))
    }
}

/** No Android or Firebase application is initialized in these JVM availability checks. */
class DefaultFirestoreAdapterAvailabilityTest {
    @Test fun getRecipientProfile_blankUid_returnsInvalid() = runBlocking {
        assertEquals(OperationResult.Invalid("UID must not be blank for recipient lookup."),
            DefaultFirestoreAdapter().getRecipientProfile(""))
    }

    @Test fun getRecipientProfile_nullFirestoreInstance_returnsUnavailable() = runBlocking {
        assertEquals(OperationResult.Unavailable("Firestore service is unavailable."),
            DefaultFirestoreAdapter().getRecipientProfile("recipient-id"))
    }
}
