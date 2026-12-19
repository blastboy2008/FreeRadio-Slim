@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.freeradio.slim

import android.app.PendingIntent
import android.content.Intent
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

class RadioPlaybackService : MediaSessionService() {
    private lateinit var player: ExoPlayer
    private var standby: ExoPlayer? = null
    private var session: MediaSession? = null
    private var tier = BufferTier.QUICK
    private var failures = 0
    private var lastIcyTitle = ""
    private var activeMediaId = ""
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        player = newPlayer(tier)
        val intent = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        session = MediaSession.Builder(this, player).setSessionActivity(intent).build()
    }

    private fun newPlayer(buffer: BufferTier): ExoPlayer {
        val ms = buffer.seconds * 1000
        val load = DefaultLoadControl.Builder()
            .setBufferDurationsMs(ms, ms, ms, ms)
            .setPrioritizeTimeOverSizeThresholds(true).build()
        return ExoPlayer.Builder(this).setLoadControl(load).build().apply {
            setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            setHandleAudioBecomingNoisy(true)
            addListener(object : Player.Listener {
                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    failures++
                    if (failures == 1) tier = BufferTier.STABLE
                    if (failures >= 3) tier = BufferTier.MAXIMUM
                    val mediaId = player.currentMediaItem?.mediaId.orEmpty()
                    if (mediaId.isNotBlank()) {
                        val now = System.currentTimeMillis()
                        scope.launch(Dispatchers.IO) {
                            val previous = RadioStationStore.readHealth(this@RadioPlaybackService, setOf(mediaId))[mediaId]
                            val failedSince = previous?.failedSince?.takeIf { it > 0L } ?: now
                            RadioStationStore.saveHealth(
                                this@RadioPlaybackService,
                                mapOf(mediaId to StationHealth(false, failedSince, now))
                            )
                        }
                    }
                }
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY) {
                        failures = 0
                        val mediaId = player.currentMediaItem?.mediaId.orEmpty()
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
                    val nextId = mediaItem?.mediaId.orEmpty()
                    if (nextId != activeMediaId) {
                        activeMediaId = nextId
                        lastIcyTitle = ""
                    }
                }

                override fun onMetadata(metadata: Metadata) {
                    val entries = (0 until metadata.length()).map { metadata[it] }
                    val icyTitle = entries.filterIsInstance<IcyInfo>()
                        .lastOrNull()?.title?.trim().orEmpty()
                    val id3Frames = entries.filterIsInstance<TextInformationFrame>()
                    val id3Title = id3Frames.lastOrNull { it.id == "TIT2" }?.value?.trim().orEmpty()
                    val id3Artist = id3Frames.lastOrNull { it.id == "TPE1" }?.value?.trim()
                    val rawTitle = icyTitle.ifBlank { id3Title }
                    if (rawTitle.isBlank() || rawTitle == lastIcyTitle) return
                    updateNowPlayingMetadata(rawTitle, id3Artist)
                }
            })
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

    fun prepareNext(station: Station) {
        standby?.release()
        val next = newPlayer(tier)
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
        scope.cancel()
        standby?.release()
        session?.run { player.release(); release() }
        super.onDestroy()
    }
}
