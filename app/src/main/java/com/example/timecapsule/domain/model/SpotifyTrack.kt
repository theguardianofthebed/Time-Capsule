package com.example.timecapsule.domain.model

data class SpotifyTrack(
    val id: String,
    val name: String,
    val artistNames: String,
    val artworkUrl: String? = null
)
