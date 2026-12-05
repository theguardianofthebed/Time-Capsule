package com.example.timecapsule.data

import com.example.timecapsule.domain.model.SpotifyTrack
import java.io.IOException
import java.util.Properties

/** Stores only the selected track's display fields in a private draft, operation, or opened letter. */
internal fun Properties.writeSpotifyTrack(track: SpotifyTrack) {
    setProperty("spotifyTrackId", track.id)
    setProperty("spotifyTrackName", track.name)
    setProperty("spotifyArtistNames", track.artistNames)
    track.artworkUrl?.let { setProperty("spotifyArtworkUrl", it) }
}

/** Older records omit the track. A damaged stored selection requires recovery from its source. */
internal fun Properties.readSpotifyTrack(): SpotifyTrack? {
    val id = getProperty("spotifyTrackId") ?: return null
    val name = getProperty("spotifyTrackName") ?: throw IOException("Saved song title is missing.")
    val artists = getProperty("spotifyArtistNames") ?: throw IOException("Saved song artists are missing.")
    return try {
        SpotifyTrack(id, name, artists, getProperty("spotifyArtworkUrl"))
    } catch (error: IllegalArgumentException) {
        throw IOException("Saved song information is invalid.", error)
    }
}
