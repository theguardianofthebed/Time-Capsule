package com.example.timecapsule.data.publication

import com.example.timecapsule.data.session.StorageSession
import com.example.timecapsule.domain.model.CapsuleLock
import com.example.timecapsule.domain.model.FrozenCapsuleOperation
import com.example.timecapsule.domain.model.FrozenOperationRecord
import com.example.timecapsule.domain.model.LocationTarget
import com.example.timecapsule.domain.model.LockMode
import com.example.timecapsule.domain.model.OriginalPhotoFormat
import com.example.timecapsule.domain.model.PublicationPhase
import com.example.timecapsule.domain.model.RetainedOriginalPhoto
import com.example.timecapsule.domain.model.SpotifyTrack
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import java.util.Properties

/**
 * Durable UID-scoped submission records. Supply a directory under Android noBackupFilesDir.
 * Call on an I/O dispatcher. Every write completes and syncs before upload/publication may start.
 * A process-wide lock also serializes independent instances during Activity recreation.
 */
class FrozenOperationJournal(
    private val root: File
) {
    /** Identifies the private store when coordinating attempts across recreated instances. */
    val storageIdentity: String
        get() = root.canonicalPath

    companion object {
        private val access = StorageSession.lock
    }

    /**
     * Creates a frozen record or updates its progress without changing the logical capsule.
     * A different snapshot for an existing ID is rejected, including after FAILED or SENT.
     * Phase changes must be authorized by the publication coordinator's actual network results.
     */
    fun save(session: StorageSession, record: FrozenOperationRecord) = synchronized(access) {
        session.requireOwner(record.operation.senderUid)
        val operation = record.operation
        operation.verify()
        record.replacementDraftId?.let {
            require(record.phase == PublicationPhase.ABANDONED && it != operation.capsuleId &&
                it.matches(Regex("[A-Za-z0-9_-]+")))
        }
        require(!record.replacementPrepared || record.replacementDraftId != null)
        val previous = load(operation.senderUid, operation.capsuleId)
        require(previous == null || (previous.operation.snapshotDigest == operation.snapshotDigest &&
            (operation.isOpaque || (!previous.operation.isOpaque &&
                previous.operation.canonicalPayload() == operation.canonicalPayload())))) {
            "This capsule ID already belongs to different frozen content."
        }
        saveOpaqueCompaction(record)
    }

    /**
     * Internal compaction helper saving opaque recovery records during account cleanup.
     * Restricted to cleanup compaction only.
     */
    private fun saveOpaqueCompaction(record: FrozenOperationRecord) {
        val destination = target(record.operation.senderUid, record.operation.capsuleId)
        val directory = destination.parentFile ?: throw IOException("Invalid journal directory.")
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw IOException("Cannot create private operation storage.")
        }
        val temporary = File.createTempFile("operation-", ".partial", directory)
        try {
            temporary.outputStream().use { stream ->
                encode(record).store(stream, null)
                stream.fd.sync()
            }
            Files.move(temporary.toPath(), destination.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temporary.delete()
        }
    }

    /** Reads and validates one identity; corrupted data is an error, never an absent operation. */
    fun load(uid: String, capsuleId: String): FrozenOperationRecord? = read(uid, capsuleId, null)

    private fun read(uid: String, capsuleId: String, migrationSession: StorageSession?): FrozenOperationRecord? = synchronized(access) {
        val source = target(uid, capsuleId)
        if (!source.exists()) return@synchronized null
        try {
            val fields = Properties().apply { source.inputStream().use { load(it) } }
            val version = fields.required("version")
            require(fields.required("senderUid") == uid)
            require(fields.required("capsuleId") == capsuleId)
            val isOpaque = fields.getProperty("isOpaque", "false").toBooleanStrict()
            require(version == "1" || version == "2" || version == "3") {
                "Unsupported operation format."
            }
            if (isOpaque) {
                val operation = FrozenCapsuleOperation.opaque(uid, capsuleId, fields.required("snapshotDigest"))
                operation.verify()
                val hadPhotoProp = fields.getProperty("hadPhoto")
                val hadPhoto = hadPhotoProp?.toBooleanStrictOrNull() ?: true
                val record = FrozenOperationRecord(
                    operation = operation,
                    phase = PublicationPhase.valueOf(fields.required("phase")),
                    photoAcknowledged = fields.getProperty("photoAcknowledged", "false").toBooleanStrict(),
                    hasUnresolvedWrite = fields.getProperty("hasUnresolvedWrite", "false").toBooleanStrict(),
                    terminalRejectionConfirmed = fields.getProperty("terminalRejectionConfirmed", "false").toBooleanStrict(),
                    hadPhoto = hadPhoto,
                    hadSpotifyTrack = fields.getProperty("hadSpotifyTrack", "false").toBooleanStrict()
                )
                if (version == "1" && migrationSession != null) {
                    migrationSession.requireOwner(uid)
                    saveOpaqueCompaction(record)
                }
                return@synchronized record
            }
            val recipientUid = fields.required("recipientUid")
            val text = fields.required("text")
            val photo = fields.getProperty("photoFile")?.let { name ->
                RetainedOriginalPhoto(uid, capsuleId, name,
                    OriginalPhotoFormat.valueOf(fields.required("photoFormat")),
                    fields.required("photoSize").toLong(), fields.required("photoHash"))
            }
            val location = fields.getProperty("latitude")?.let {
                LocationTarget(it.toDouble(), fields.required("longitude").toDouble(),
                    fields.required("radius").toDouble())
            }
            val spotifyTrack = fields.getProperty("spotifyTrackId")?.let { id ->
                SpotifyTrack(
                    id = id,
                    name = fields.required("spotifyTrackName"),
                    artistNames = fields.required("spotifyArtistNames"),
                    artworkUrl = fields.getProperty("spotifyArtworkUrl")
                )
            }
            val operation = FrozenCapsuleOperation(
                capsuleId, uid, recipientUid, fields.getProperty("title"),
                text, CapsuleLock(LockMode.valueOf(fields.required("lockMode")),
                    fields.getProperty("unlockAt")?.let(Instant::parse), location),
                fields.required("creationZone"), photo, fields.required("snapshotDigest"),
                isOpaque = false,
                spotifyTrack = spotifyTrack,
                senderDisplayName = fields.getProperty("senderDisplayName"),
                recipientDisplayName = fields.getProperty("recipientDisplayName")
            )
            operation.verify()
            FrozenOperationRecord(operation, PublicationPhase.valueOf(fields.required("phase")),
                fields.getProperty("photoAcknowledged", "false").toBooleanStrict(),
                fields.getProperty("hasUnresolvedWrite", "false").toBooleanStrict(),
                fields.getProperty("terminalRejectionConfirmed", "false").toBooleanStrict(),
                fields.getProperty("replacementDraftId"),
                fields.getProperty("replacementPrepared", "false").toBooleanStrict(),
                hadPhoto = photo != null)
        } catch (error: RuntimeException) {
            throw IOException("Saved capsule operation is invalid; do not start a new send.", error)
        }
    }

    /** Atomically reads and updates progress without allowing a timeout to overwrite a later ACK. */
    fun update(
        session: StorageSession,
        uid: String,
        capsuleId: String,
        change: (FrozenOperationRecord) -> FrozenOperationRecord
    ): FrozenOperationRecord = synchronized(access) {
        val current = load(uid, capsuleId) ?: throw IOException("Saved operation is missing.")
        val updated = change(current)
        require(updated.operation.senderUid == uid && updated.operation.capsuleId == capsuleId)
        save(session, updated)
        updated
    }

    /** Lists only the current UID's durable operations for foreground recovery. */
    fun list(uid: String, migrationSession: StorageSession? = null): List<FrozenOperationRecord> = synchronized(access) {
        val directory = accountDirectory(uid)
        if (!directory.exists()) return@synchronized emptyList()
        val files = directory.listFiles() ?: throw IOException("Cannot read operation storage.")
        files.filter { it.isFile && it.extension == "properties" }.sortedBy { it.name }.map {
            read(uid, it.nameWithoutExtension, migrationSession)
                ?: throw IOException("Operation disappeared during recovery.")
        }
    }

    /**
     * Compacts unresolved operations for [uid] into opaque recovery records by scrubbing
     * sensitive content payload fields (text, title, photo reference).
     * Deletes resolved (SENT) or ABANDONED records from local disk.
     */
    fun compactAccountDataToOpaque(uid: String): List<String> = synchronized(access) {
        if (uid.isBlank()) return@synchronized emptyList()
        val directory = accountDirectory(uid)
        if (directory.isDirectory) {
            val partials = directory.listFiles { file -> file.extension == "partial" }
                ?: throw IOException("Cannot inspect operation storage.")
            partials.forEach { Files.deleteIfExists(it.toPath()) }
        }
        val records = list(uid)
        val opaqueIds = mutableListOf<String>()
        for (record in records) {
            val operation = record.operation
            val destination = target(uid, operation.capsuleId)
            if (record.phase == PublicationPhase.SENT || record.phase == PublicationPhase.ABANDONED) {
                if (destination.exists() && !destination.delete()) {
                    throw IOException("Cannot delete resolved operation file: $destination")
                }
            } else {
                val hadPhoto = record.hadPhoto || operation.photo != null
                val hadSpotifyTrack = record.hadSpotifyTrack || operation.spotifyTrack != null
                val opaqueOperation = FrozenCapsuleOperation.opaque(uid, operation.capsuleId, operation.snapshotDigest)
                val opaqueRecord = record.copy(
                    operation = opaqueOperation,
                    hadPhoto = hadPhoto,
                    hadSpotifyTrack = hadSpotifyTrack,
                    replacementDraftId = null,
                    replacementPrepared = false
                )
                saveOpaqueCompaction(opaqueRecord)
                opaqueIds.add(operation.capsuleId)
            }
        }
        opaqueIds
    }

    /** Deletes all operation records for [uid] during full account erasure. */
    fun clearAccountData(uid: String): Unit = synchronized(access) {
        if (uid.isBlank()) return@synchronized
        val dir = accountDirectory(uid)
        if (dir.exists()) {
            if (!dir.deleteRecursively() || dir.exists()) {
                throw IOException("Failed to delete operation journal directory for $uid")
            }
        }
    }

    /** Encodes explicit versioned fields; provider URIs and server-generated timestamps are excluded. */
    private fun encode(record: FrozenOperationRecord): Properties = Properties().apply {
        val operation = record.operation
        setProperty(
            "version",
            when {
                operation.isOpaque -> "2"
                operation.senderDisplayName != null || operation.recipientDisplayName != null -> "3"
                operation.spotifyTrack != null -> "2"
                else -> "1"
            }
        )
        if (operation.isOpaque) {
            setProperty("isOpaque", "true")
            setProperty("capsuleId", operation.capsuleId)
            setProperty("senderUid", operation.senderUid)
            setProperty("snapshotDigest", operation.snapshotDigest)
            setProperty("phase", record.phase.name)
            setProperty("hadPhoto", (record.hadPhoto || operation.photo != null).toString())
            setProperty("hadSpotifyTrack", record.hadSpotifyTrack.toString())
            setProperty("photoAcknowledged", record.photoAcknowledged.toString())
            setProperty("hasUnresolvedWrite", record.hasUnresolvedWrite.toString())
            setProperty("terminalRejectionConfirmed", record.terminalRejectionConfirmed.toString())
            return@apply
        }
        setProperty("capsuleId", operation.capsuleId)
        setProperty("senderUid", operation.senderUid)
        setProperty("recipientUid", operation.recipientUid)
        operation.senderDisplayName?.let { setProperty("senderDisplayName", it) }
        operation.recipientDisplayName?.let { setProperty("recipientDisplayName", it) }
        operation.title?.let { setProperty("title", it) }
        setProperty("text", operation.text)
        setProperty("creationZone", operation.creationZone)
        setProperty("snapshotDigest", operation.snapshotDigest)
        setProperty("phase", record.phase.name)
        setProperty("photoAcknowledged", record.photoAcknowledged.toString())
        setProperty("hasUnresolvedWrite", record.hasUnresolvedWrite.toString())
        setProperty("terminalRejectionConfirmed", record.terminalRejectionConfirmed.toString())
        record.replacementDraftId?.let { setProperty("replacementDraftId", it) }
        setProperty("replacementPrepared", record.replacementPrepared.toString())
        setProperty("lockMode", operation.lock.mode.name)
        operation.lock.unlockAt?.let { setProperty("unlockAt", it.toString()) }
        operation.lock.location?.let {
            setProperty("latitude", it.latitude.toString())
            setProperty("longitude", it.longitude.toString())
            setProperty("radius", it.radiusMeters.toString())
        }
        operation.photo?.let {
            setProperty("photoFile", it.privateFileName)
            setProperty("photoFormat", it.format.name)
            setProperty("photoSize", it.sizeBytes.toString())
            setProperty("photoHash", it.sha256)
        }
        operation.spotifyTrack?.let {
            setProperty("spotifyTrackId", it.id)
            setProperty("spotifyTrackName", it.name)
            setProperty("spotifyArtistNames", it.artistNames)
            it.artworkUrl?.let { artworkUrl ->
                setProperty("spotifyArtworkUrl", artworkUrl)
            }
        }
    }

    /** Rejects partial required records instead of guessing values during recovery. */
    private fun Properties.required(key: String): String =
        getProperty(key) ?: throw IOException("Missing operation field: $key")

    /** Restricts operation names to one path component. */
    private fun target(uid: String, capsuleId: String): File {
        require(capsuleId.matches(Regex("[A-Za-z0-9_-]+"))) { "Invalid capsule ID." }
        return File(accountDirectory(uid), "$capsuleId.properties")
    }

    /** Hashes the account key so unrelated UIDs cannot select another account's records. */
    private fun accountDirectory(uid: String): File {
        require(uid.isNotBlank()) { "An authenticated account is required." }
        val key = MessageDigest.getInstance("SHA-256").digest(uid.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(root, key)
    }
}
