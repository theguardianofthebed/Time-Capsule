package com.example.timecapsule.data.adapter

import android.content.Context
import com.example.timecapsule.config.FirebaseConfig
import com.example.timecapsule.domain.location.LocationQualifier
import com.example.timecapsule.domain.model.Availability
import com.example.timecapsule.domain.model.CapsuleLock
import com.example.timecapsule.domain.model.CapsuleSummary
import com.example.timecapsule.domain.model.ForegroundLocationSample
import com.example.timecapsule.domain.model.LocationTarget
import com.example.timecapsule.domain.model.LockMode
import com.example.timecapsule.data.media.AndroidOriginalImageProbe
import com.example.timecapsule.domain.model.OriginalPhotoFormat
import com.example.timecapsule.domain.model.OriginalPhotoLimits
import com.example.timecapsule.domain.model.ProtectedCapsuleContent
import com.example.timecapsule.domain.model.QualificationFailureReason
import com.example.timecapsule.domain.model.RecipientProfile
import com.example.timecapsule.domain.model.RecipientUnlockRequirements
import com.example.timecapsule.domain.model.SendStatus
import com.example.timecapsule.domain.model.SpotifyTrack
import com.example.timecapsule.domain.model.UnlockConfirmationKind
import com.example.timecapsule.domain.model.UnlockVerificationOutcome
import com.example.timecapsule.domain.result.OperationResult
import java.time.Instant
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

private sealed interface TransactionUnlockResult {
    object AlreadyUnlocked : TransactionUnlockResult
    object UnlockedSuccess : TransactionUnlockResult
    object NotFound : TransactionUnlockResult
    object NotRecipient : TransactionUnlockResult
    object LocationSampleMissing : TransactionUnlockResult
    object InvalidTargetLocation : TransactionUnlockResult
    data class LocationDisqualified(val reason: QualificationFailureReason) : TransactionUnlockResult
    data class UnsupportedMode(val mode: String) : TransactionUnlockResult
}

/**
 * Production implementation of [FirestoreAdapter] bound to [FirebaseConfig.getMemoryOnlyFirestore].
 * Enforces memory-only cache configuration before returning the Firestore SDK instance.
 */
class DefaultFirestoreAdapter(
    private val contextSupplier: () -> Context? = { null },
    private val storageAdapter: StorageAdapter? = null,
    private val firestoreSupplier: (() -> FirebaseFirestore?)? = null
) : FirestoreAdapter {

    override fun isAvailable(): Boolean {
        val ctx = contextSupplier()
        return ctx != null && FirebaseConfig.isFirebaseAvailable(ctx)
    }

    override fun firestoreInstance(): FirebaseFirestore? {
        return firestoreSupplier?.invoke() ?: FirebaseConfig.getMemoryOnlyFirestore(contextSupplier())
    }

    override suspend fun getRecipientProfile(uid: String): OperationResult<RecipientProfile> {
        val cleanUid = uid.trim()
        if (cleanUid.isBlank()) {
            return OperationResult.Invalid("UID must not be blank for recipient lookup.")
        }

        val instance = firestoreInstance()
            ?: return OperationResult.Unavailable("Firestore service is unavailable.")

        return try {
            val doc = instance.collection("recipientDirectory")
                .document(cleanUid)
                .get(Source.SERVER)
                .await()

            if (doc.metadata.hasPendingWrites() || doc.metadata.isFromCache) {
                return OperationResult.Unavailable("Profile snapshot is unconfirmed or cached.")
            }

            if (!doc.exists()) {
                return OperationResult.Invalid("No recipient found with UID: $cleanUid")
            }

            val docUid = doc.getString("uid")
            if (docUid.isNullOrBlank() || docUid != cleanUid) {
                return OperationResult.Invalid("Profile document UID missing or mismatched.")
            }

            val displayName = doc.getString("displayName")
            if (displayName.isNullOrBlank()) {
                return OperationResult.Invalid("Profile display name is missing or blank.")
            }

            OperationResult.Success(RecipientProfile(uid = cleanUid, displayName = displayName))
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            mapFirestoreException(e)
        }
    }

    override suspend fun saveRecipientProfile(profile: RecipientProfile): OperationResult<Unit> {
        val cleanUid = profile.uid.trim()
        val cleanName = profile.displayName.trim()
        if (cleanUid.isBlank()) {
            return OperationResult.Invalid("User UID must not be blank when saving profile.")
        }

        val instance = firestoreInstance()
            ?: return OperationResult.Unavailable("Firestore service is unavailable.")

        val data = mapOf(
            "uid" to cleanUid,
            "displayName" to cleanName
        )

        return try {
            instance.collection("recipientDirectory")
                .document(cleanUid)
                .set(data)
                .await()
            OperationResult.Success(Unit)
        } catch (e: Exception) {
            mapFirestoreException(e)
        }
    }

    override suspend fun readRecipientUnlockRequirements(
        capsuleId: String,
        recipientUid: String
    ): OperationResult<RecipientUnlockRequirements> {
        val cleanCapsuleId = capsuleId.trim()
        val cleanRecipientUid = recipientUid.trim()
        if (cleanCapsuleId.isBlank() || cleanRecipientUid.isBlank()) {
            return OperationResult.Invalid("Capsule ID and recipient UID must not be blank.")
        }

        val instance = firestoreInstance()
            ?: return OperationResult.Unavailable("Firestore service is unavailable.")

        return try {
            val doc = instance.collection("capsules")
                .document(cleanCapsuleId)
                .get(Source.SERVER)
                .await()

            if (!doc.exists()) {
                return OperationResult.Invalid("Capsule not found with ID: $cleanCapsuleId")
            }

            val docRecipientId = doc.getString("recipientId")
            if (docRecipientId != cleanRecipientUid) {
                return OperationResult.Denied("Only the designated recipient can unlock this capsule.")
            }

            // P0: Reject entire unconfirmed/cached metadata snapshot.
            if (doc.metadata.hasPendingWrites() || doc.metadata.isFromCache) {
                return OperationResult.Unavailable("Capsule metadata is unconfirmed or cached.")
            }
            val unlocked = doc.getBoolean("unlocked") ?: false

            val lockModeStr = doc.getString("lockMode") ?: "TIME"
            val lockMode = when (lockModeStr) {
                "TIME" -> LockMode.TIME
                "LOCATION" -> LockMode.LOCATION
                "BOTH", "TIME_AND_LOCATION" -> LockMode.TIME_AND_LOCATION
                else -> return OperationResult.Invalid("Unsupported lock mode: $lockModeStr")
            }

            val unlockAtTimestamp = doc.getTimestamp("unlockAt")
            val unlockAtInstant = unlockAtTimestamp?.toInstant()

            val locMap = doc.get("location") as? Map<*, *>
            val locationTarget = if (locMap != null) {
                val lat = (locMap["latitude"] as? Number)?.toDouble()
                val lng = (locMap["longitude"] as? Number)?.toDouble()
                val radiusM = (locMap["radiusM"] as? Number)?.toDouble()
                if (lat != null && lng != null && radiusM != null && lat.isFinite() && lng.isFinite() && radiusM == 150.0) {
                    LocationTarget(latitude = lat, longitude = lng, radiusMeters = radiusM)
                } else {
                    if (lockMode == LockMode.LOCATION || lockMode == LockMode.TIME_AND_LOCATION) {
                        return OperationResult.Invalid("Capsule location target is malformed or invalid.")
                    }
                    null
                }
            } else {
                if (lockMode == LockMode.LOCATION || lockMode == LockMode.TIME_AND_LOCATION) {
                    return OperationResult.Invalid("Location lock mode requires a target location.")
                }
                null
            }

            val unlockedAtTimestamp = doc.getTimestamp("unlockedAt")
            val unlockedAtInstant = unlockedAtTimestamp?.toInstant()

            OperationResult.Success(
                RecipientUnlockRequirements(
                    capsuleId = cleanCapsuleId,
                    recipientUid = cleanRecipientUid,
                    unlocked = unlocked,
                    lockMode = lockMode,
                    unlockAt = unlockAtInstant,
                    locationTarget = locationTarget,
                    unlockedAt = unlockedAtInstant
                )
            )
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            mapFirestoreException(e)
        }
    }

    override suspend fun verifyRecipientUnlockDetailed(
        capsuleId: String,
        recipientUid: String,
        locationSample: ForegroundLocationSample?,
        clockNanosSupplier: () -> Long
    ): OperationResult<UnlockVerificationOutcome> {
        val cleanCapsuleId = capsuleId.trim()
        val cleanRecipientUid = recipientUid.trim()
        if (cleanCapsuleId.isBlank() || cleanRecipientUid.isBlank()) {
            return OperationResult.Invalid("Capsule ID and recipient UID must not be blank.")
        }

        val instance = firestoreInstance()
            ?: return OperationResult.Unavailable("Firestore service is unavailable.")

        return try {
            val docRef = instance.collection("capsules").document(cleanCapsuleId)

            /**
             * Atomic Firestore transaction for recipient unlock verification.
             * Atomically reads, verifies, and updates the capsule document within [runTransaction]:
             * 1. Reads current capsule document inside transaction via [Transaction.get].
             * 2. Idempotency: Returns [TransactionUnlockResult.AlreadyUnlocked] if `unlocked == true`.
             * 3. Authorization: Verifies `recipientId == recipientUid`.
             * 4. For LOCATION/BOTH modes: Evaluates location sample quality, age (0..60s), accuracy (<=100m),
             *    and target distance (<=150m) using [LocationQualifier.qualify] with fresh [clockNanosSupplier]
             *    on EVERY callback execution retry.
             * 5. Atomicity & Server Timestamp: Updates `unlocked = true` and `unlockedAt = FieldValue.serverTimestamp()`
             *    inside the transaction. Server rules enforce `request.time >= resource.data.unlockAt` for TIME/BOTH.
             */
            val result = instance.runTransaction<TransactionUnlockResult> { transaction ->
                val snapshot = transaction.get(docRef)
                if (!snapshot.exists()) {
                    return@runTransaction TransactionUnlockResult.NotFound
                }

                val docRecipientId = snapshot.getString("recipientId")
                if (docRecipientId != cleanRecipientUid) {
                    return@runTransaction TransactionUnlockResult.NotRecipient
                }

                val unlocked = snapshot.getBoolean("unlocked") ?: false
                if (unlocked) {
                    return@runTransaction TransactionUnlockResult.AlreadyUnlocked
                }

                val lockModeStr = snapshot.getString("lockMode") ?: "TIME"
                val mode = when (lockModeStr) {
                    "TIME" -> LockMode.TIME
                    "LOCATION" -> LockMode.LOCATION
                    "BOTH", "TIME_AND_LOCATION" -> LockMode.TIME_AND_LOCATION
                    else -> return@runTransaction TransactionUnlockResult.UnsupportedMode(lockModeStr)
                }

                if (mode == LockMode.LOCATION || mode == LockMode.TIME_AND_LOCATION) {
                    if (locationSample == null) {
                        return@runTransaction TransactionUnlockResult.LocationSampleMissing
                    }

                    val locMap = snapshot.get("location") as? Map<*, *>
                    val lat = (locMap?.get("latitude") as? Number)?.toDouble()
                    val lng = (locMap?.get("longitude") as? Number)?.toDouble()
                    val radiusM = (locMap?.get("radiusM") as? Number)?.toDouble()

                    if (lat == null || lng == null || radiusM == null || !lat.isFinite() || !lng.isFinite() || radiusM != 150.0) {
                        return@runTransaction TransactionUnlockResult.InvalidTargetLocation
                    }

                    val target = LocationTarget(latitude = lat, longitude = lng, radiusMeters = radiusM)
                    val currentMonotonicNanos = clockNanosSupplier()
                    val qualification = LocationQualifier.qualify(target, locationSample, currentMonotonicNanos)

                    if (!qualification.isQualifying) {
                        return@runTransaction TransactionUnlockResult.LocationDisqualified(qualification.reason)
                    }
                }

                transaction.update(docRef, mapOf(
                    "unlocked" to true,
                    "unlockedAt" to FieldValue.serverTimestamp()
                ))

                TransactionUnlockResult.UnlockedSuccess
            }.await()

            when (result) {
                is TransactionUnlockResult.UnlockedSuccess -> OperationResult.Success(
                    UnlockVerificationOutcome(Availability.AVAILABLE, UnlockConfirmationKind.FIRST_UNLOCK_CONFIRMED)
                )
                is TransactionUnlockResult.AlreadyUnlocked -> OperationResult.Success(
                    UnlockVerificationOutcome(Availability.AVAILABLE, UnlockConfirmationKind.ALREADY_UNLOCKED)
                )
                is TransactionUnlockResult.NotFound -> OperationResult.Invalid("Capsule not found with ID: $cleanCapsuleId")
                is TransactionUnlockResult.NotRecipient -> OperationResult.Denied("Only the designated recipient can unlock this capsule.")
                is TransactionUnlockResult.LocationSampleMissing -> OperationResult.Denied("Location sample is required to unlock location-restricted capsule.")
                is TransactionUnlockResult.InvalidTargetLocation -> OperationResult.Invalid("Capsule location target is missing or malformed.")
                is TransactionUnlockResult.LocationDisqualified -> {
                    when (result.reason) {
                        QualificationFailureReason.OUTSIDE_RADIUS -> OperationResult.Denied("Current location is outside target radius.")
                        QualificationFailureReason.STALE_SAMPLE -> OperationResult.Unavailable("Location sample is stale. Please acquire a fresh location.")
                        QualificationFailureReason.POOR_ACCURACY -> OperationResult.Unavailable("Location sample accuracy is too poor (must be <= 100m).")
                        QualificationFailureReason.FUTURE_TIMESTAMP -> OperationResult.Unavailable("Location sample timestamp is invalid.")
                        QualificationFailureReason.INVALID_COORDINATES -> OperationResult.Invalid("Location sample contains invalid coordinates.")
                        QualificationFailureReason.INVALID_TARGET -> OperationResult.Invalid("Target location is invalid or does not have 150m radius.")
                        QualificationFailureReason.MISSING_SAMPLE -> OperationResult.Denied("Location sample is missing.")
                        QualificationFailureReason.NONE -> OperationResult.Denied("Location qualification failed.")
                    }
                }
                is TransactionUnlockResult.UnsupportedMode -> OperationResult.Invalid("Unsupported lock mode: ${result.mode}")
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            try {
                val checkDoc = instance.collection("capsules").document(cleanCapsuleId).get(Source.SERVER).await()
                if (checkDoc.exists() &&
                    !checkDoc.metadata.hasPendingWrites() &&
                    !checkDoc.metadata.isFromCache &&
                    checkDoc.getString("recipientId") == cleanRecipientUid &&
                    checkDoc.getBoolean("unlocked") == true) {
                    return OperationResult.Success(
                        UnlockVerificationOutcome(Availability.AVAILABLE, UnlockConfirmationKind.RECONCILED_AVAILABLE)
                    )
                }
            } catch (nested: Exception) {
                if (nested is CancellationException) throw nested
                // Fall back to original mapped exception if verification check fails
            }
            mapFirestoreUnlockException(e)
        }
    }

    override suspend fun verifyRecipientUnlock(
        capsuleId: String,
        recipientUid: String,
        locationSample: ForegroundLocationSample?,
        clockNanosSupplier: () -> Long
    ): OperationResult<Availability> {
        return when (val res = verifyRecipientUnlockDetailed(capsuleId, recipientUid, locationSample, clockNanosSupplier)) {
            is OperationResult.Success -> OperationResult.Success(res.data.availability)
            is OperationResult.Invalid -> OperationResult.Invalid(res.message)
            is OperationResult.Denied -> OperationResult.Denied(res.message)
            is OperationResult.Unavailable -> OperationResult.Unavailable(res.message)
            is OperationResult.OutcomeUnknown -> OperationResult.OutcomeUnknown(res.capsuleId, res.message)
        }
    }

    override suspend fun readProtectedContent(
        capsuleId: String,
        recipientUid: String
    ): OperationResult<ProtectedCapsuleContent> = withContext(Dispatchers.IO) {
        val cleanCapsuleId = capsuleId.trim()
        val cleanRecipientUid = recipientUid.trim()
        if (cleanCapsuleId.isBlank() || cleanRecipientUid.isBlank()) {
            return@withContext OperationResult.Invalid("Capsule ID and recipient UID must not be blank.")
        }
        val firestore = firestoreInstance()
            ?: return@withContext OperationResult.Unavailable("Firestore is unavailable.")

        try {
            val doc = firestore.collection("protectedContent").document(cleanCapsuleId)
                .get(Source.SERVER).await()

            if (!doc.exists()) {
                return@withContext OperationResult.Invalid("Capsule content is missing on the server.")
            }

            if (doc.metadata.isFromCache || doc.metadata.hasPendingWrites()) {
                return@withContext OperationResult.Unavailable("Authoritative server response required for protected content.")
            }

            val text = doc.getString("text")
            val photoObjectPath = doc.getString("photoObjectPath")
            val spotifyTrack = (doc.get("spotifyTrack") as? Map<*, *>)?.let { track ->
                val id = track["id"] as? String
                val name = track["name"] as? String
                val artistNames = track["artistNames"] as? String

                if (id == null || name == null || artistNames == null) return@let null
                val artwork = (track["artworkUrl"] as? String)?.takeIf { SpotifyTrack.isValidArtworkUrl(it) }
                try {
                    SpotifyTrack(id, name, artistNames, artwork)
                } catch (_: IllegalArgumentException) {
                    // A malformed optional attachment must not hide a readable message or photo.
                    null
                }
            }
            var photoBytes: ByteArray? = null
            var photoFormat: OriginalPhotoFormat? = null

            if (!photoObjectPath.isNullOrBlank()) {
                val storage = storageAdapter
                if (storage != null) {
                    val downloadRes = storage.downloadPhotoBytes(
                        photoObjectPath,
                        OriginalPhotoLimits.MAX_BYTES
                    )
                    val downloaded = when (downloadRes) {
                        is OperationResult.Success -> downloadRes.data
                        is OperationResult.Denied -> return@withContext downloadRes
                        is OperationResult.Invalid -> return@withContext downloadRes
                        is OperationResult.Unavailable -> return@withContext downloadRes
                        is OperationResult.OutcomeUnknown -> return@withContext downloadRes
                    }
                    photoFormat = AndroidOriginalImageProbe.inspect(downloaded)
                        ?: return@withContext OperationResult.Unavailable("Downloaded photo cannot be decoded.")
                    photoBytes = downloaded
                }
            }

            OperationResult.Success(
                ProtectedCapsuleContent(
                    capsuleId = cleanCapsuleId,
                    text = text,
                    photoObjectPath = photoObjectPath,
                    photoBytes = photoBytes,
                    photoFormat = photoFormat,
                    spotifyTrack = spotifyTrack
                )
            )
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            mapFirestoreException(e)
        }
    }

    override suspend fun getSentCapsuleSummaries(senderUid: String): OperationResult<List<CapsuleSummary>> {
        val cleanUid = senderUid.trim()
        if (cleanUid.isBlank()) {
            return OperationResult.Invalid("Sender UID must not be blank.")
        }
        val instance = firestoreInstance()
            ?: return OperationResult.Unavailable("Firestore service is unavailable.")

        return try {
            val querySnapshot = instance.collection("capsules")
                .whereEqualTo("senderId", cleanUid)
                .get(Source.SERVER)
                .await()

            val summaries = mutableListOf<CapsuleSummary>()
            for (doc in querySnapshot.documents) {
                if (doc.metadata.hasPendingWrites() || doc.metadata.isFromCache) {
                    continue // Reject unconfirmed or cached documents
                }
                val summary = parseCapsuleSummaryFromDoc(doc) ?: continue
                if (summary.senderUid == cleanUid) {
                    summaries.add(summary)
                }
            }
            val sorted = summaries.sortedWith(
                compareByDescending<CapsuleSummary> { it.createdAt ?: Instant.EPOCH }
                    .thenBy { it.capsuleId }
            )
            OperationResult.Success(sorted)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            mapFirestoreException(e)
        }
    }

    override suspend fun getReceivedCapsuleSummaries(recipientUid: String): OperationResult<List<CapsuleSummary>> {
        val cleanUid = recipientUid.trim()
        if (cleanUid.isBlank()) {
            return OperationResult.Invalid("Recipient UID must not be blank.")
        }
        val instance = firestoreInstance()
            ?: return OperationResult.Unavailable("Firestore service is unavailable.")

        return try {
            val querySnapshot = instance.collection("capsules")
                .whereEqualTo("recipientId", cleanUid)
                .get(Source.SERVER)
                .await()

            val summaries = mutableListOf<CapsuleSummary>()
            for (doc in querySnapshot.documents) {
                if (doc.metadata.hasPendingWrites() || doc.metadata.isFromCache) {
                    continue // Reject unconfirmed or cached documents
                }
                val summary = parseCapsuleSummaryFromDoc(doc) ?: continue
                if (summary.recipientUid == cleanUid) {
                    summaries.add(summary)
                }
            }
            val sorted = summaries.sortedWith(
                compareByDescending<CapsuleSummary> { it.createdAt ?: Instant.EPOCH }
                    .thenBy { it.capsuleId }
            )
            OperationResult.Success(sorted)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            mapFirestoreException(e)
        }
    }

    override suspend fun getCapsuleSummary(capsuleId: String, uid: String): OperationResult<CapsuleSummary> {
        val cleanCapsuleId = capsuleId.trim()
        val cleanUid = uid.trim()
        if (cleanCapsuleId.isBlank() || cleanUid.isBlank()) {
            return OperationResult.Invalid("Capsule ID and UID must not be blank.")
        }
        val instance = firestoreInstance()
            ?: return OperationResult.Unavailable("Firestore service is unavailable.")

        return try {
            val doc = instance.collection("capsules")
                .document(cleanCapsuleId)
                .get(Source.SERVER)
                .await()

            if (!doc.exists()) {
                return OperationResult.Invalid("Capsule not found with ID: $cleanCapsuleId")
            }
            if (doc.metadata.hasPendingWrites() || doc.metadata.isFromCache) {
                return OperationResult.Unavailable("Capsule metadata is unconfirmed or cached.")
            }

            val summary = parseCapsuleSummaryFromDoc(doc)
                ?: return OperationResult.Invalid("Capsule metadata is malformed.")

            if (summary.senderUid != cleanUid && summary.recipientUid != cleanUid) {
                return OperationResult.Denied("Access denied. User is not a participant of this capsule.")
            }

            OperationResult.Success(summary)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            mapFirestoreException(e)
        }
    }

    private fun parseCapsuleSummaryFromDoc(doc: DocumentSnapshot): CapsuleSummary? {
        val capsuleId = doc.id.ifBlank { doc.getString("capsuleId") ?: "" }
        if (capsuleId.isBlank()) return null

        val senderId = doc.getString("senderId") ?: return null
        val recipientId = doc.getString("recipientId") ?: return null
        if (senderId.isBlank() || recipientId.isBlank()) return null

        val lockModeStr = doc.getString("lockMode") ?: "TIME"
        val lockMode = when (lockModeStr) {
            "TIME" -> LockMode.TIME
            "LOCATION" -> LockMode.LOCATION
            "BOTH", "TIME_AND_LOCATION" -> LockMode.TIME_AND_LOCATION
            else -> return null
        }

        val unlockAtInstant = doc.getTimestamp("unlockAt")?.toInstant()

        val locMap = doc.get("location") as? Map<*, *>
        val locationTarget = if (locMap != null) {
            val lat = (locMap["latitude"] as? Number)?.toDouble()
            val lng = (locMap["longitude"] as? Number)?.toDouble()
            val radiusM = (locMap["radiusM"] as? Number)?.toDouble()
            if (lat != null && lng != null && radiusM != null && lat.isFinite() && lng.isFinite() && radiusM == 150.0) {
                LocationTarget(latitude = lat, longitude = lng, radiusMeters = radiusM)
            } else {
                if (lockMode == LockMode.LOCATION || lockMode == LockMode.TIME_AND_LOCATION) return null
                null
            }
        } else {
            if (lockMode == LockMode.LOCATION || lockMode == LockMode.TIME_AND_LOCATION) return null
            null
        }

        val lock = CapsuleLock(mode = lockMode, unlockAt = unlockAtInstant, location = locationTarget)

        val unlocked = doc.getBoolean("unlocked") ?: false
        val unlockedAtInstant = doc.getTimestamp("unlockedAt")?.toInstant()

        val availability = if (unlocked) Availability.AVAILABLE else Availability.LOCKED

        val title = doc.getString("title")?.takeIf { it.isNotBlank() }
        val createdAtInstant = doc.getTimestamp("createdAt")?.toInstant()
        val creationZone = doc.getString("creationZone")
        val photoPath = doc.getString("photoPath")
        val hasPhoto = doc.getBoolean("hasPhoto") ?: (!photoPath.isNullOrBlank())

        val senderDisplayName = doc.getString("senderDisplayName")
        val recipientDisplayName = doc.getString("recipientDisplayName")

        return CapsuleSummary(
            capsuleId = capsuleId,
            senderUid = senderId,
            recipientUid = recipientId,
            lock = lock,
            sendStatus = SendStatus.SENT,
            availability = availability,
            title = title,
            createdAt = createdAtInstant,
            creationZone = creationZone,
            hasPhoto = hasPhoto,
            unlockedAt = unlockedAtInstant,
            senderDisplayName = senderDisplayName,
            recipientDisplayName = recipientDisplayName
        )
    }

    private fun <T> mapFirestoreUnlockException(e: Exception): OperationResult<T> {
        if (e is CancellationException) throw e
        return when (e) {
            is FirebaseNetworkException -> {
                OperationResult.Unavailable("Network unavailable during unlock verification.")
            }
            is FirebaseFirestoreException -> {
                when (e.code) {
                    FirebaseFirestoreException.Code.UNAVAILABLE,
                    FirebaseFirestoreException.Code.DEADLINE_EXCEEDED -> {
                        OperationResult.Unavailable("Service unavailable. Check your connection and retry.")
                    }
                    FirebaseFirestoreException.Code.PERMISSION_DENIED -> {
                        OperationResult.Denied("Unlock authorization denied or unlock time not reached.")
                    }
                    else -> {
                        OperationResult.Denied("Firestore unlock failed: ${e.message}")
                    }
                }
            }
            else -> {
                OperationResult.Denied("Unlock verification failed: ${e.localizedMessage ?: e.message}")
            }
        }
    }

    private fun <T> mapFirestoreException(e: Exception): OperationResult<T> {
        if (e is CancellationException) throw e
        return when (e) {
            is FirebaseNetworkException -> {
                OperationResult.Unavailable("Network unavailable during Firestore operation.")
            }
            is FirebaseFirestoreException -> {
                when (e.code) {
                    FirebaseFirestoreException.Code.UNAVAILABLE,
                    FirebaseFirestoreException.Code.DEADLINE_EXCEEDED -> {
                        OperationResult.Unavailable("Service unavailable. Check your connection and retry.")
                    }
                    FirebaseFirestoreException.Code.PERMISSION_DENIED -> {
                        OperationResult.Denied("Access denied. Check the signed-in account.")
                    }
                    else -> {
                        OperationResult.Denied("The service rejected this request. Check your account access.")
                    }
                }
            }
            else -> {
                OperationResult.Denied("The request could not be completed. Check your account and retry.")
            }
        }
    }
}
