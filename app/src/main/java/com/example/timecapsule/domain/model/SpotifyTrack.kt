package com.example.timecapsule.domain.model

import java.net.URI
import java.net.URISyntaxException

/** A validated Spotify attachment that can be rendered after the capsule content is authorized. */
data class SpotifyTrack(
    val id: String,
    val name: String,
    val artistNames: String,
    val artworkUrl: String? = null
) {
    init {
        require(id.matches(TRACK_ID)) { "Invalid Spotify track ID." }
        require(name.isNotBlank() && name.length <= 500) { "Invalid Spotify track name." }
        require(artistNames.isNotBlank() && artistNames.length <= 1000) { "Invalid Spotify artists." }
        require(artworkUrl == null || isValidArtworkUrl(artworkUrl)) { "Invalid Spotify artwork URL." }
    }

    companion object {
        private val TRACK_ID = Regex("[A-Za-z0-9]{22}")

        /** Limits optional cover requests to the Spotify image CDN used by the lookup service. */
        fun isValidArtworkUrl(value: String): Boolean {
            if (value.length > 2048) return false
            val uri = try {
                URI(value)
            } catch (_: URISyntaxException) {
                return false
            }
            return uri.scheme == "https" && uri.rawAuthority == "i.scdn.co" &&
                !uri.rawPath.isNullOrEmpty() && uri.rawPath.length > 1
        }
    }
}
