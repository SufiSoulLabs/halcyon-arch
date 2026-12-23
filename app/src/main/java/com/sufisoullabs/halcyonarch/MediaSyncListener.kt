package com.sufisoullabs.halcyonarch

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.service.notification.NotificationListenerService

/**
 * Zero-mic passive music sync across Spotify, YouTube Music, Apple Music, and local players.
 * Purely event-driven (zero polling, zero audio capture): reads playback state and extracts
 * a soft dominant accent color from the playing track's album art.
 */
class MediaSyncListener : NotificationListenerService() {

    private var sessionManager: MediaSessionManager? = null
    private val tracked = mutableMapOf<MediaController, MediaController.Callback>()

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        syncControllers(controllers.orEmpty())
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        val mgr = getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager ?: return
        sessionManager = mgr
        val comp = ComponentName(this, MediaSyncListener::class.java)
        runCatching {
            mgr.addOnActiveSessionsChangedListener(sessionsListener, comp)
            syncControllers(mgr.getActiveSessions(comp))
        }
    }

    override fun onListenerDisconnected() {
        clearControllers()
        sessionManager?.removeOnActiveSessionsChangedListener(sessionsListener)
        HalcyonStore.updateSong(SongState(isPlaying = false))
        super.onListenerDisconnected()
    }

    private fun syncControllers(controllers: List<MediaController>) {
        clearControllers()
        for (c in controllers) {
            val cb = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: PlaybackState?) = publishBestSession()
                override fun onMetadataChanged(metadata: MediaMetadata?) = publishBestSession()
            }
            c.registerCallback(cb)
            tracked[c] = cb
        }
        publishBestSession()
    }

    private fun publishBestSession() {
        val playing = tracked.keys.firstOrNull { c ->
            c.playbackState?.state == PlaybackState.STATE_PLAYING
        }
        if (playing == null) {
            HalcyonStore.updateSong(SongState(isPlaying = false))
            return
        }
        val meta = playing.metadata
        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        val art = meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
        HalcyonStore.updateSongFromBitmap(isPlaying = true, title = title, art = art)
    }

    private fun clearControllers() {
        for ((c, cb) in tracked) runCatching { c.unregisterCallback(cb) }
        tracked.clear()
    }
}
