package com.example.timecapsule.data.publication

import com.example.timecapsule.data.session.StorageSession
import com.example.timecapsule.data.media.OriginalPhotoStore
import com.example.timecapsule.data.media.PhotoDraftJournal
import com.example.timecapsule.data.media.PhotoDraftRecord
import com.example.timecapsule.domain.model.CapsuleDraft
import com.example.timecapsule.domain.model.FrozenCapsuleOperation
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Local handoff for safe replacement drafts and clearing completed compose buffers. */
interface PublicationDraftStore {
    /** Copies a definitely abandoned send to one new editable identity, requiring recipient confirmation. */
    suspend fun replacement(session: StorageSession, operation: FrozenCapsuleOperation, newId: String): CapsuleDraft
    /** Clears only this completed capsule's editable buffer, leaving independent drafts intact. */
    suspend fun clearConfirmed(session: StorageSession, operation: FrozenCapsuleOperation): Boolean
}

/** Uses non-backed-up originals and the existing private draft journal; no provider URI is reopened. */
class PrivatePublicationDrafts(
    private val originals: OriginalPhotoStore,
    private val drafts: PhotoDraftJournal
) : PublicationDraftStore {
    /** Persists a replacement before releasing any previous editable photo reference. */
    override suspend fun replacement(session: StorageSession, operation: FrozenCapsuleOperation, newId: String): CapsuleDraft =
        withContext(Dispatchers.IO) {
            require(!operation.isOpaque) { "Opaque evidence cannot create an editable draft." }
            require(newId != operation.capsuleId && newId.matches(Regex("[A-Za-z0-9_-]+")))
            synchronized(StorageSession.lock) { session.requireOwner(operation.senderUid) }
            val current = drafts.load(operation.senderUid)
            if (current != null && current.capsuleId != operation.capsuleId && current.capsuleId != newId) {
                throw IOException("A different editable draft already exists.")
            }
            if (current?.capsuleId == newId) return@withContext asDraft(operation, current)
            val copy = operation.photo?.let { original ->
                originals.retain(session, operation.senderUid, newId, original.format.mimeType,
                    originals.verify(original).inputStream()).also {
                    check(it.sha256 == original.sha256) { "Replacement photo changed." }
                }
            }
            val lockLocation = operation.lock.location
            val locName = lockLocation?.let {
                String.format(Locale.US, "%.4f, %.4f", it.latitude, it.longitude)
            }
            val candidate = PhotoDraftRecord(
                newId,
                operation.title ?: "",
                operation.text,
                copy,
                lockLocation,
                locName,
                operation.spotifyTrack
            )
            val saved = try {
                drafts.replaceIfCurrent(session, operation.senderUid, operation.capsuleId, candidate)
            } catch (cancelled: CancellationException) {
                if (copy != null) {
                    try {
                        val verified = drafts.load(operation.senderUid)?.photo
                        if (verified != copy) {
                            originals.file(copy).delete()
                        }
                    } catch (_: Exception) {
                        // Preserve copy if journal status is unreadable/uncertain to prevent a dangling reference.
                    }
                }
                throw cancelled
            } catch (error: Exception) {
                if (copy != null) {
                    try {
                        val verified = drafts.load(operation.senderUid)?.photo
                        if (verified != copy) {
                            originals.file(copy).delete()
                        }
                    } catch (_: Exception) {
                        // Preserve copy if journal status is unreadable/uncertain to prevent a dangling reference.
                    }
                }
                throw error
            }
            if (copy != null && saved.photo != copy) originals.file(copy).delete()
            // A frozen upload copy may still be needed for remote cleanup; only the distinct
            // editable reference can be released here after the new journal is durable.
            current?.photo?.takeIf { it != operation.photo && it != saved.photo }?.let {
                originals.file(it).delete()
            }
            asDraft(operation, saved)
        }

    /** Removes raw text/photo from the old compose buffer only after confirmed publication. */
    override suspend fun clearConfirmed(session: StorageSession, operation: FrozenCapsuleOperation): Boolean =
        withContext(Dispatchers.IO) {
            synchronized(StorageSession.lock) { session.requireOwner(operation.senderUid) }
            val cleared = drafts.clearIfCurrent(session, operation.senderUid, operation.capsuleId)
                ?: return@withContext false
            cleared.photo?.takeIf { it != operation.photo }?.let { originals.file(it).delete() }
            true
        }

    /** Maps the saved replacement to an editable draft; confirmation is intentionally reset. */
    private fun asDraft(operation: FrozenCapsuleOperation, saved: PhotoDraftRecord): CapsuleDraft {
        saved.photo?.let { originals.verify(it) }
        val updatedLock = operation.lock.copy(location = saved.locationTarget ?: operation.lock.location)
        val locationName = saved.locationName ?: operation.lock.location?.let {
            String.format(Locale.US, "%.4f, %.4f", it.latitude, it.longitude)
        }
        return CapsuleDraft(saved.capsuleId, operation.recipientUid, saved.text,
            saved.photo?.let { originals.file(it).toURI().toString() }, updatedLock,
            title = saved.title.ifBlank { null }, isRecipientConfirmed = false,
            locationName = locationName,
            originalPhoto = saved.photo,
            creationZone = operation.creationZone,
            spotifyTrack = saved.spotifyTrack)
    }
}
