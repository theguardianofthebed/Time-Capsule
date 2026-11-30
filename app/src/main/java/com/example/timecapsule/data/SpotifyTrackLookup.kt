
package com.example.timecapsule.data

import com.example.timecapsule.domain.model.SpotifyTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Retrieves Spotify track metadata through the local Firebase Functions Emulator.
 * Spotify credentials remain on the server and are never stored in the Android app.
 */
class SpotifyTrackLookup {

    companion object {
        private const val ENDPOINT =
            "http://10.0.2.2:5001/demo-timecapsule/us-central1/lookupSpotifyTrack"
    }

    suspend fun lookup(trackUrl: String): SpotifyTrack = withContext(Dispatchers.IO) {
        val encodedUrl = URLEncoder.encode(trackUrl.trim(), "UTF-8")
        val connection = (URL("$ENDPOINT?url=$encodedUrl").openConnection()
            as HttpURLConnection)

        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("Accept", "application/json")

            val statusCode = connection.responseCode
            val responseStream = if (statusCode in 200..299) {
                connection.inputStream
            } else {
                connection.errorStream
            }

            val responseBody = responseStream?.bufferedReader()?.use {
                it.readText()
            }.orEmpty()

            val json = JSONObject(responseBody)

            if (statusCode !in 200..299) {
                throw IOException(
                    json.optString("error", "Spotify track lookup failed.")
                )
            }

            val artistsJson = json.getJSONArray("artistNames")
            val artists = (0 until artistsJson.length()).map { index ->
                artistsJson.getString(index)
            }

            SpotifyTrack(
                id = json.getString("id"),
                name = json.getString("name"),
                artistNames = artists.joinToString(", "),
                artworkUrl = json.optString("artworkUrl")
                    .takeIf { it.isNotBlank() && it != "null" }
            )
        } finally {
            connection.disconnect()
        }
    }
}
