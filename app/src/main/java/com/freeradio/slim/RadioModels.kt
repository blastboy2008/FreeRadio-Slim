package com.freeradio.slim

data class Station(
    val id: String,
    val name: String,
    val url: String,
    val genre: String = "Other",
    val country: String = "",
    val bitrate: Int = 0,
    val codec: String = "",
    val countryCode: String = "",
    val lastCheckOk: Boolean? = null,
    val isCustom: Boolean = false
)

data class TrackFile(
    val uri: String,
    val title: String,
    val artist: String,
    val album: String,
    val bitrate: Int = 0
)

data class RadioCountry(
    val code: String,
    val name: String,
    val stationCount: Int
)

data class StationHealth(
    val working: Boolean,
    val failedSince: Long = 0L,
    val lastCheckedAt: Long = 0L
)

enum class BufferTier(val seconds: Int) {
    QUICK(5), STABLE(20), MAXIMUM(60)
}

data class GenreOption(val tag: String, val label: String)
