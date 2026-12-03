package com.viju.radiochannels

import android.content.SharedPreferences
import android.media.audiofx.LoudnessEnhancer
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import java.io.File

class PlayerService : MediaSessionService() {
    private var session: MediaSession? = null
    private var cache: SimpleCache? = null
    private var enhancer: LoudnessEnhancer? = null
    private var audioSession = 0
    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "boost") applyBoost()
    }

    private fun applyBoost() {
        try {
            enhancer?.release()
            enhancer = null
            val on = getSharedPreferences("rc", MODE_PRIVATE).getBoolean("boost", false)
            if (on && audioSession != 0) {
                val e = LoudnessEnhancer(audioSession)
                e.setTargetGain(400)
                e.setEnabled(true)
                enhancer = e
            }
        } catch (e: Exception) { }
    }

    override fun onCreate() {
        super.onCreate()
        val attrs = AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
            .setUsage(C.USAGE_MEDIA)
            .build()
        // A small disk cache smooths over short network drops and replays recent audio without re-downloading.
        val c = SimpleCache(File(cacheDir, "media"), LeastRecentlyUsedCacheEvictor(300L * 1024 * 1024), StandaloneDatabaseProvider(this))
        cache = c
        val dataSources = CacheDataSource.Factory().setCache(c)
            .setUpstreamDataSourceFactory(DefaultDataSource.Factory(this))
        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSources))
            .setAudioAttributes(attrs, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
        player.addListener(object : Player.Listener {
            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                audioSession = audioSessionId
                applyBoost()
            }
        })
        session = MediaSession.Builder(this, player).build()
        getSharedPreferences("rc", MODE_PRIVATE).registerOnSharedPreferenceChangeListener(prefListener)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onDestroy() {
        getSharedPreferences("rc", MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(prefListener)
        enhancer?.release()
        session?.let { it.player.release(); it.release() }
        session = null
        cache?.release()
        cache = null
        super.onDestroy()
    }
}
