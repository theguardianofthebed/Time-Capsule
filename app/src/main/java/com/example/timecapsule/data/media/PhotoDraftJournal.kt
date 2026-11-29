package com.example.timecapsule.data.media

import com.example.timecapsule.data.session.StorageSession
import com.example.timecapsule.domain.model.OriginalPhotoFormat
import com.example.timecapsule.domain.model.RetainedOriginalPhoto
import com.example.timecapsule.domain.model.SpotifyTrack
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import com.example.timecapsule.domain.model.LocationTarget
import java.util.Properties
import java.util.UUID

/** Private draft fields needed to resume the same original after process death. */
data class PhotoDraftRecord(
    val capsuleId: String,
    val title: String,
    val text: String,
    val photo: RetainedOriginalPhoto?,
    val locationTarget: LocationTarget? = null,
    val locationName: String? = null,
    val spotifyTrack: SpotifyTrack? = null
)

/** Atomically replaces one UID-scoped draft record; callers serialize access and use I/O threads. */
open class PhotoDraftJournal(
    private val root: File
) {
    companion object {
        private val access = StorageSession.lock
    }

    /** Persists a draft before old original bytes are eligible for local cleanup. */
    open fun save(session: StorageSession, uid: String, draft: PhotoDraftRecord): Unit = synchronized(access) {
        session.requireOwner(uid)
        require(draft.photo == null || (draft.photo.ownerUid == uid &&
            draft.photo.capsuleId == draft.capsuleId))
        if (!root.isDirectory && !root.mkdirs()) throw IOException("Cannot create draft storage.")
        val properties = Properties().apply {
            setProperty("capsuleId", draft.capsuleId)
            setProperty("title", draft.title)
            setProperty("text", draft.text)
            draft.photo?.let {
                setProperty("file", it.privateFileName)
                setProperty("format", it.format.name)
                setProperty("size", it.sizeBytes.toString())
                setProperty("hash", it.sha256)
            }
            draft.locationTarget?.let {
                setProperty("locLat", it.latitude.toString())
                setProperty("locLng", it.longitude.toString())
                setProperty("locRadius", it.radiusMeters.toString())
            }
            draft.locationName?.let {
                setProperty("locName", it)
            }
            draft.spotifyTrack?.let { track ->
                setProperty("spotifyTrackId", track.id)
                setProperty("spotifyTrackName", track.name)
                setProperty("spotifyArtistNames", track.artistNames)
                track.artworkUrl?.let {
                    setProperty("spotifyArtworkUrl", it)
                }
            }
        }
        val temporary = File.createTempFile("draft-", ".partial", root)
        try {
            temporary.outputStream().use { output ->
                properties.store(output, null)
                output.fd.sync()
            }
            Files.move(temporary.toPath(), target(uid).toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temporary.delete()
        }
    }

    /** Loads only the requested UID's fields; malformed records fail visibly instead of disappearing. */
    open fun load(uid: String): PhotoDraftRecord? = synchronized(access) {
        val file = target(uid)
        if (!file.exists()) return@synchronized null
        val properties = Properties().apply { file.inputStream().use { load(it) } }
        val id = properties.getProperty("capsuleId") ?: throw IOException("Draft is incomplete.")
        val name = properties.getProperty("file")
        val photo = if (name == null) null else try {
            RetainedOriginalPhoto(uid, id, name,
                OriginalPhotoFormat.valueOf(properties.getProperty("format")),
                properties.getProperty("size").toLong(), properties.getProperty("hash"))
        } catch (error: RuntimeException) {
            throw IOException("Saved photo information is invalid.", error)
        }
        val latStr = properties.getProperty("locLat")
        val lngStr = properties.getProperty("locLng")
        val locName = properties.getProperty("locName")
        val locationTarget = if (latStr != null && lngStr != null) {
            try {
                val lat = latStr.toDouble()
                val lng = lngStr.toDouble()
                if (lat.isFinite() && lat in -90.0..90.0 && lng.isFinite() && lng in -180.0..180.0) {
                    LocationTarget(latitude = lat, longitude = lng, radiusMeters = LocationTarget.FIXED_RADIUS_METERS)
                } else null
            } catch (_: Exception) {
                null
            }
        } else null
        val restoredName = if (locationTarget != null) locName else null

        val spotifyTrack = properties.getProperty("spotifyTrackId")?.let { id ->
            val name = properties.getProperty("spotifyTrackName")
                ?: throw IOException("Saved Spotify track information is incomplete.")
            val artistNames = properties.getProperty("spotifyArtistNames")
                ?: throw IOException("Saved Spotify track information is incomplete.")

            SpotifyTrack(
                id = id,
                name = name,
                artistNames = artistNames,
                artworkUrl = properties.getProperty("spotifyArtworkUrl")
            )
        }

        PhotoDraftRecord(
            id,
            properties.getProperty("title", ""),
            properties.getProperty("text", ""),
            photo,
            locationTarget,
            restoredName,
            spotifyTrack
        )
    }

    /** Replaces only the expected old draft; an already-created replacement keeps all later edits. */
    open fun replaceIfCurrent(
        session: StorageSession,
        uid: String,
        expectedId: String,
        replacement: PhotoDraftRecord
    ): PhotoDraftRecord = synchronized(access) {
        session.requireOwner(uid)
        val current = load(uid)
        if (current?.capsuleId == replacement.capsuleId) return@synchronized current
        if (current != null && current.capsuleId != expectedId) {
            throw IOException("A different editable draft already exists.")
        }
        save(session, uid, replacement)
        replacement
    }

    /** Clears a completed compose buffer without removing a newer independent draft. */
    open fun clearIfCurrent(session: StorageSession, uid: String, capsuleId: String): PhotoDraftRecord? = synchronized(access) {
        session.requireOwner(uid)
        val current = load(uid) ?: return@synchronized null
        if (current.capsuleId != capsuleId) return@synchronized null
        save(session, uid, PhotoDraftRecord(UUID.randomUUID().toString(), "", "", null))
        current
    }

    /** Clears compose buffer journal for [uid] during account cleanup. */
    open fun clearAccountData(uid: String): Unit = synchronized(access) {
        if (uid.isBlank()) return@synchronized
        // An interrupted atomic replace can leave an unowned temporary draft in this shared directory.
        if (root.isDirectory) {
            val partials = root.listFiles { file -> file.name.startsWith("draft-") && file.extension == "partial" }
                ?: throw IOException("Cannot inspect private draft storage.")
            partials.forEach { Files.deleteIfExists(it.toPath()) }
        }
        val file = target(uid)
        if (file.exists()) {
            try {
                Files.deleteIfExists(file.toPath())
            } catch (_: Exception) {
                file.delete()
            }
            if (file.exists()) {
                throw IOException("Failed to delete photo draft journal file for $uid")
            }
        }
    }

    /** Hashes the UID to isolate journals without putting account identifiers in file names. */
    private fun target(uid: String): File {
        val key = MessageDigest.getInstance("SHA-256").digest(uid.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(root, "$key.properties")
    }
}
