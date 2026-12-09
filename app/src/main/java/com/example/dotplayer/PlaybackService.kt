package com.example.dotplayer

import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

/** Keeps the music playing in the background and remembers where you stopped in every folder. */
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() { saveProgress(); handler.postDelayed(this, 5000) }
    }

    override fun onCreate() {
        super.onCreate()
        val player = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder().setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).setUsage(C.USAGE_MEDIA).build(),
                true // pause when another app takes the audio, e.g. a call
            )
            .setHandleAudioBecomingNoisy(true) // pause when headphones are unplugged
            .build()
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                handler.removeCallbacks(ticker)
                saveProgress()
                if (isPlaying) handler.postDelayed(ticker, 5000)   // while playing, save every 5 seconds
            }
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) { saveProgress() }
            override fun onPlaybackStateChanged(playbackState: Int) { saveProgress() }
            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int
            ) { saveProgress() }
        })
        session = MediaSession.Builder(this, player).build()
    }

    /** Saves "track id | position" for the folder of the current song. A finished book is forgotten. */
    private fun saveProgress() {
        val p = session?.player ?: return
        val item = p.currentMediaItem ?: return
        val folder = item.mediaMetadata.extras?.getString("folder") ?: return
        val e = getSharedPreferences("progress", MODE_PRIVATE).edit()
        if (p.playbackState == Player.STATE_ENDED) e.remove(folder)
        else {
            e.putString(folder, "${item.mediaId}|${p.currentPosition}")
            getSharedPreferences("settings", MODE_PRIVATE).edit().putString("lastFolder", folder).apply()
        }
        e.apply()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        saveProgress()
        val p = session?.player
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        saveProgress()
        session?.run { player.release(); release() }
        session = null
        super.onDestroy()
    }
}