package com.example.timecapsule.ui

import android.widget.ImageView
import coil.dispose
import coil.load
import coil.request.CachePolicy
import com.example.timecapsule.domain.model.SpotifyTrack

/** Replaces only changed artwork and keeps private capsule artwork out of Coil's shared caches. */
internal fun ImageView.showSpotifyArtwork(url: String?) {
    val approvedUrl = url?.takeIf { SpotifyTrack.isValidArtworkUrl(it) }
    if (tag == approvedUrl) return
    tag = approvedUrl
    dispose()
    setImageDrawable(null)
    if (approvedUrl != null) {
        load(approvedUrl) {
            diskCachePolicy(CachePolicy.DISABLED)
            memoryCachePolicy(CachePolicy.DISABLED)
        }
    }
}
