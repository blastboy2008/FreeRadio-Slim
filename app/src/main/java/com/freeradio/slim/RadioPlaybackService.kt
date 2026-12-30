package com.freeradio.slim

import android.app.PendingIntent
import android.content.Intent
import android.net.ConnectivityManager
import android.content.SharedPreferences
import android.media.audiofx.BassBoost
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Metadata
import androidx.media3.common.Player
import androidx.media3.extractor.metadata.icy.IcyInfo
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import kotlinx.coroutines.*

@androidx.media3.common.util.UnstableApi
class RadioPlaybackService : MediaSessionService() {
    private lateinit var player: ExoPlayer
    private var standby: ExoPlayer? = null
    private var session: MediaSession? = null
    private lateinit var preferences: SharedPreferences
    private var bufferSeconds = 5
    private var bassBoostPercent = 0
    private var bassBoost: BassBoost? = null
    private var lastIcyTitle = ""
    private var activeMediaId = ""
    private val failedInQueue = mutableSetOf<String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var connectivityManager: ConnectivityManager? = null
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) = refreshNetworkQuality()
        override fun onLost(network: android.net.Network) = refreshNetworkQuality()
        override fun onCapabilitiesChanged(
            network: android.net.Network,
            networkCapabilities: android.net.NetworkCapabilities
        ) = refreshNetworkQuality()
    }

    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        when (key) {
            "buffer_seconds" -> {
                // Apply the requested buffer to the next player instance. Rebuilding the
                // active ExoPlayer here interrupts live radio, so never restart playback
                // merely because the user adjusted this setting.
                bufferSeconds = prefs.getFloat("buffer_seconds", 5f).toInt().coerceIn(5, 60)
            }
            "player_volume" -> {
                if (::player.isInitialized) {
                    player.volume = prefs.getFloat("player_volume", 1f).coerceIn(0f, 1f)
                }
                standby?.volume = prefs.getFloat("player_volume", 1f).coerceIn(0f, 1f)
            }
            "bass_boost" -> {
                bassBoostPercent = prefs.getFloat("bass_boost", 0f).toInt().coerceIn(0, 100)
                applyBassBoost()
            }
            "mobile_stream_quality" -> {
                if (::player.isInitialized) applyStreamQuality(player)
                standby?.let(::applyStreamQuality)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        preferences = getSharedPreferences(RadioStationStore.PREFS, MODE_PRIVATE)
        bufferSeconds = preferences.getFloat("buffer_seconds", 5f).toInt().coerceIn(5, 60)
        bassBoostPercent = preferences.getFloat("bass_boost", 0f).toInt().coerceIn(0, 100)
        player = newPlayer(bufferSeconds)
        player.volume = preferences.getFloat("player_volume", 1f).coerceIn(0f, 1f)
        val intent = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        session = MediaSession.Builder(this, player).setSessionActivity(intent).build()
        preferences.registerOnSharedPreferenceChangeListener(preferenceListener)
        connectivityManager = getSystemService(ConnectivityManager::class.java)
        runCatching { connectivityManager?.registerDefaultNetworkCallback(networkCallback) }
    }

    private fun newPlayer(bufferSeconds: Int): ExoPlayer {
        val minBufferMs = bufferSeconds.coerceIn(5, 60) * 1000
        val maxBufferMs = (minBufferMs * 2).coerceAtMost(120_000)
        val load = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                minBufferMs,
                maxBufferMs,
                minBufferMs.coerceAtMost(1_000),
                minBufferMs.coerceAtMost(3_000)
            )
            .setPrioritizeTimeOverSizeThresholds(true).build()
        val createdPlayer = ExoPlayer.Builder(this).setLoadControl(load).build()
        createdPlayer.volume = if (::preferences.isInitialized) {
            preferences.getFloat("player_volume", 1f).coerceIn(0f, 1f)
        } else 1f
        applyStreamQuality(createdPlayer)
        createdPlayer.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build(),
            true
        )
        createdPlayer.setHandleAudioBecomingNoisy(true)
        createdPlayer.addListener(object : Player.Listener {
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                if (!::player.isInitialized || createdPlayer !== player) return
                val mediaId = createdPlayer.currentMediaItem?.mediaId.orEmpty()
                if (mediaId.isBlank()) return

                failedInQueue += mediaId
                val now = System.currentTimeMillis()
                scope.launch(Dispatchers.IO) {
                    val previous = RadioStationStore.readHealth(this@RadioPlaybackService, setOf(mediaId))[mediaId]
                    val failedSince = previous?.failedSince?.takeIf { it > 0L } ?: now
                    RadioStationStore.saveHealth(
                        this@RadioPlaybackService,
                        mapOf(mediaId to StationHealth(false, failedSince, now))
                    )
                }
                scope.launch {
                    delay(250)
                    advancePastFailedStation(createdPlayer, mediaId)
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (!::player.isInitialized || createdPlayer !== player) return
                if (playbackState == Player.STATE_READY) {
                    applyBassBoost()
                    applyStreamQuality(createdPlayer)
                    val mediaId = createdPlayer.currentMediaItem?.mediaId.orEmpty()
                    if (mediaId.isNotBlank()) {
                        val now = System.currentTimeMillis()
                        scope.launch(Dispatchers.IO) {
                            RadioStationStore.saveHealth(
                                this@RadioPlaybackService,
                                mapOf(mediaId to StationHealth(true, 0L, now))
                            )
                        }
                    }
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (!::player.isInitialized || createdPlayer !== player) return
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) {
                    failedInQueue.clear()
                }
                val nextId = mediaItem?.mediaId.orEmpty()
                if (nextId != activeMediaId) {
                    activeMediaId = nextId
                    lastIcyTitle = ""
                }
                applyStreamQuality(createdPlayer)
            }

            override fun onMetadata(metadata: Metadata) {
                if (!::player.isInitialized || createdPlayer !== player) return
                val entries = (0 until metadata.length()).map { metadata[it] }
                val icyTitle = entries.filterIsInstance<IcyInfo>()
                    .lastOrNull()?.title?.trim().orEmpty()
                val id3Frames = entries.filterIsInstance<TextInformationFrame>()
                val id3Title = id3Frames.lastOrNull { it.id == "TIT2" }?.values?.firstOrNull()?.trim().orEmpty()
                val id3Artist = id3Frames.lastOrNull { it.id == "TPE1" }?.values?.firstOrNull()?.trim()
                val rawTitle = icyTitle.ifBlank { id3Title }
                if (rawTitle.isBlank() || rawTitle == lastIcyTitle) return
                updateNowPlayingMetadata(rawTitle, id3Artist)
            }
        })
        return createdPlayer
    }

    private fun refreshNetworkQuality() {
        scope.launch {
            if (::player.isInitialized) applyStreamQuality(player)
            standby?.let(::applyStreamQuality)
        }
    }

    private fun isWifiConnected(): Boolean {
        val manager = connectivityManager ?: getSystemService(ConnectivityManager::class.java)
        val network = manager?.activeNetwork ?: return false
        return manager.getNetworkCapabilities(network)
            ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
    }

    private fun applyStreamQuality(target: ExoPlayer) {
        if (!::preferences.isInitialized) return
        val mode = preferences.getString("mobile_stream_quality", "balanced") ?: "balanced"
        val capBitrate = !isWifiConnected() && mode != "best"
        val maximumAudioBitrate = if (capBitrate) 128_000 else Int.MAX_VALUE
        target.trackSelectionParameters = target.trackSelectionParameters
            .buildUpon()
            .setMaxAudioBitrate(maximumAudioBitrate)
            .build()
    }

    private fun advancePastFailedStation(source: ExoPlayer, failedId: String) {
        if (source !== player || source.currentMediaItem?.mediaId != failedId) return
        val count = source.mediaItemCount
        if (count <= 1) {
            source.pause()
            return
        }

        val startIndex = source.currentMediaItemIndex
        val nextIndex = (1 until count)
            .map { step -> (startIndex + step) % count }
            .firstOrNull { index ->
                val candidateId = source.getMediaItemAt(index).mediaId
                candidateId.isBlank() || candidateId !in failedInQueue
            }

        if (nextIndex == null) {
            source.pause()
        } else {
            source.seekTo(nextIndex, C.TIME_UNSET)
            source.prepare()
            source.play()
        }
    }

    private fun updateNowPlayingMetadata(rawTitle: String, suppliedArtist: String? = null) {
        val index = player.currentMediaItemIndex
        val currentItem = player.currentMediaItem ?: return
        if (index == C.INDEX_UNSET) return

        lastIcyTitle = rawTitle
        val parts = rawTitle.split(Regex("\\s[-–—]\\s"), limit = 2)
        val stationName = currentItem.mediaMetadata.albumTitle?.toString()
            ?: currentItem.mediaMetadata.title?.toString()
            ?: "Internet radio"
        val updatedMetadata = currentItem.mediaMetadata.buildUpon()
            .setTitle(if (parts.size == 2) parts[1].trim() else rawTitle)
            .setArtist(
                suppliedArtist?.takeIf { it.isNotBlank() }
                    ?: if (parts.size == 2) parts[0].trim()
                    else currentItem.mediaMetadata.artist?.toString() ?: stationName
            )
            .setAlbumTitle(stationName)
            .build()

        // Same stream URL, metadata only: ExoPlayer can keep the active MediaSource
        // and update MediaSession/lock-screen metadata without restarting playback.
        player.replaceMediaItem(
            index,
            currentItem.buildUpon().setMediaMetadata(updatedMetadata).build()
        )
    }

    private fun applyBassBoost() {
        if (!::player.isInitialized) return
        bassBoost?.release()
        bassBoost = null
        if (bassBoostPercent <= 0) return

        val audioSessionId = player.audioSessionId
        if (audioSessionId <= 0) return

        try {
            val effect = BassBoost(0, audioSessionId)
            if (!effect.hasControl() || !effect.strengthSupported) {
                effect.release()
                return
            }
            effect.setStrength((bassBoostPercent * 10).toShort())
            effect.enabled = true
            bassBoost = effect
        } catch (_: RuntimeException) {
            // BassBoost is optional and not supported by every Android audio implementation.
            bassBoost = null
        }
    }

    private fun rebuildPlayer(requestedSeconds: Int) {
        if (!::player.isInitialized) return
        val safeSeconds = requestedSeconds.coerceIn(5, 60)
        if (safeSeconds == bufferSeconds) return

        val previous = player
        val items = (0 until previous.mediaItemCount).map { previous.getMediaItemAt(it) }
        val currentIndex = previous.currentMediaItemIndex
        val shouldResume = previous.playWhenReady

        bufferSeconds = safeSeconds
        standby?.release()
        standby = null
        bassBoost?.release()
        bassBoost = null

        val replacement = newPlayer(bufferSeconds)
        player = replacement
        session?.setPlayer(replacement)

        if (items.isNotEmpty()) {
            replacement.setMediaItems(items, currentIndex.coerceIn(0, items.lastIndex), C.TIME_UNSET)
            replacement.prepare()
            replacement.playWhenReady = shouldResume
        }
        previous.release()
    }

    fun prepareNext(station: Station) {
        standby?.release()
        val next = newPlayer(bufferSeconds)
        standby = next
        next.setMediaItem(MediaItem.Builder().setUri(station.url).setMediaId(station.id)
            .setMediaMetadata(androidx.media3.common.MediaMetadata.Builder().setTitle(station.name).setArtist(station.country).build()).build())
        next.prepare()
        scope.launch {
            withTimeoutOrNull(12000) {
                while (next.playbackState != Player.STATE_READY && next.playbackState != Player.STATE_ENDED) delay(100)
            }
        }
    }

    fun playStation(station: Station) {
        val ready = standby
        if (ready != null && ready.currentMediaItem?.mediaId == station.id && ready.playbackState == Player.STATE_READY) {
            val old = player
            ready.playWhenReady = true
            session?.setPlayer(ready)
            player = ready
            standby = null
            bassBoost?.release()
            bassBoost = null
            applyBassBoost()
            old.release()
        } else {
            standby?.release(); standby = null
            player.setMediaItem(MediaItem.Builder().setUri(station.url).setMediaId(station.id)
                .setMediaMetadata(androidx.media3.common.MediaMetadata.Builder().setTitle(station.name).setArtist(station.country).build()).build())
            player.prepare(); player.play()
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session
    override fun onDestroy() {
        preferences.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        runCatching { connectivityManager?.unregisterNetworkCallback(networkCallback) }
        scope.cancel()
        bassBoost?.release()
        standby?.release()
        session?.run { player.release(); release() }
        super.onDestroy()
    }
}
