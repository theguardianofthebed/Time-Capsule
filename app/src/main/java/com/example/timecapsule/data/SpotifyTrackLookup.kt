package com.example.timecapsule.data

import com.example.timecapsule.config.FirebaseConfig
import com.example.timecapsule.domain.model.SpotifyTrack
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Retrieves only the requested track from the Functions endpoint belonging to the active project. */
class SpotifyTrackLookup {

    companion object {
        private val trackPath = Regex("/(?:intl-[A-Za-z]{2}/)?track/([A-Za-z0-9]{22})/?")

        /** Discards share query parameters and rejects other hosts and Spotify content types locally. */
        internal fun canonicalUrl(input: String): String? {
            val uri = try { URI(input.trim()) } catch (_: java.net.URISyntaxException) { return null }
            if (!uri.scheme.equals("https", true) || !uri.rawAuthority.equals("open.spotify.com", true)) return null
            val id = trackPath.matchEntire(uri.rawPath.orEmpty())?.groupValues?.get(1) ?: return null
            return "https://open.spotify.com/track/$id"
        }

        /** Uses the same backend mode as Auth and Firestore, including explicitly configured cloud builds. */
        internal fun endpoint(project: String, emulated: Boolean, host: String?): String {
            require(project.matches(Regex("[a-z0-9][a-z0-9-]*"))) { "Missing Firebase project." }
            return if (emulated) {
                require(host == FirebaseConfig.EMULATOR_HOST || host == FirebaseConfig.LOCALHOST) {
                    "Firebase emulators are unavailable."
                }
                "http://$host:${FirebaseConfig.FUNCTIONS_PORT}/$project/us-central1/lookupSpotifyTrack"
            } else {
                "https://us-central1-$project.cloudfunctions.net/lookupSpotifyTrack"
            }
        }
    }

    /** Authenticates as the originating UID and checks the returned metadata before attaching it. */
    suspend fun lookup(trackUrl: String, uid: String): SpotifyTrack = withContext(Dispatchers.IO) {
        val canonical = canonicalUrl(trackUrl) ?: throw IOException("Invalid track URL.")
        val app = FirebaseApp.getInstance()
        val project = app.options.projectId ?: throw IOException("Missing Firebase project.")
        val base = endpoint(project, FirebaseConfig.isEmulatorMode, FirebaseConfig.emulatorHost)
        val auth = FirebaseAuth.getInstance(app)
        val user = auth.currentUser?.takeIf { it.uid == uid } ?: throw IOException("Account changed.")
        val token = user.getIdToken(false).await().token ?: throw IOException("Sign in to look up songs.")
        if (auth.currentUser?.uid != uid) throw IOException("Account changed.")
        val url = URL("$base?url=${URLEncoder.encode(canonical, "UTF-8")}")
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Authorization", "Bearer $token")
            if (connection.responseCode !in 200..299) throw IOException("Song lookup failed.")
            val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            val id = json.getString("id")
            val name = json.getString("name")
            val artists = json.getJSONArray("artistNames")
            val names = (0 until artists.length()).map { artists.getString(it) }
            if (id != canonical.substringAfterLast('/') || name.isBlank() ||
                names.isEmpty() || names.any(String::isBlank)) throw IOException("Incomplete track metadata.")
            SpotifyTrack(id, name, names.joinToString(", "),
                json.optString("artworkUrl").takeIf { SpotifyTrack.isValidArtworkUrl(it) })
        } finally {
            connection.disconnect()
        }
    }
}
