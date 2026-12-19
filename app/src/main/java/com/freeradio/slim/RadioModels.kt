package com.freeradio.slim

data class Station(
    val id: String,
    val name: String,
    val url: String,
    val genre: String = "Другое",
    val country: String = "",
    val bitrate: Int = 0,
    val codec: String = ""
)
data class TrackFile(val uri: String, val title: String, val artist: String, val album: String, val bitrate: Int = 0)
enum class BufferTier(val seconds: Int) { QUICK(5), STABLE(20), MAXIMUM(60) }
