package com.gtaradio

import android.content.Context
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.spotify.android.appremote.api.ConnectionParams
import com.spotify.android.appremote.api.Connector
import com.spotify.android.appremote.api.SpotifyAppRemote
import com.spotify.protocol.client.CallResult
import com.spotify.protocol.types.PlayerState
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Drives the Spotify app through the App Remote SDK. Spotify itself plays the music. */
class SpotifyController(private val appContext: Context) {
    private var remote: SpotifyAppRemote? = null

    val isConnected: Boolean get() = remote?.isConnected == true

    /** Why the last connect() failed, as reported by the Spotify SDK. */
    var lastError: Throwable? = null
        private set

    /**
     * showAuth = true must be called once from an Activity so the user can approve the app.
     * After that the background service can reconnect with showAuth = false.
     */
    suspend fun connect(context: Context = appContext, showAuth: Boolean = false): Boolean {
        if (isConnected) return true
        val params = ConnectionParams.Builder(BuildConfig.SPOTIFY_CLIENT_ID)
            .setRedirectUri(BuildConfig.SPOTIFY_REDIRECT_URI)
            .showAuthView(showAuth)
            .build()
        // The SDK can stay silent forever (e.g. when it can't show its auth screen): don't wait forever.
        return withTimeoutOrNull(20_000) { suspendCancellableCoroutine { cont ->
            SpotifyAppRemote.connect(context, params, object : Connector.ConnectionListener {
                override fun onConnected(appRemote: SpotifyAppRemote) {
                    remote = appRemote
                    lastError = null
                    if (cont.isActive) cont.resume(true)
                }

                override fun onFailure(error: Throwable) {
                    remote = null
                    lastError = error
                    android.util.Log.w("GtaRadio", "Spotify connect failed", error)
                    if (cont.isActive) cont.resume(false)
                }
            })
        } } ?: false.also {
            lastError = java.util.concurrent.TimeoutException("Spotify didn't answer within 20 seconds")
        }
    }

    suspend fun play(uri: String) { remote?.playerApi?.play(uri)?.awaitResult() }
    suspend fun playerState(): PlayerState? = runCatching { remote?.playerApi?.playerState?.awaitResult() }.getOrNull()
    suspend fun seekTo(ms: Long) { remote?.playerApi?.seekTo(ms)?.awaitResult() }
    fun pause() { remote?.playerApi?.pause() }
    fun resume() { remote?.playerApi?.resume() }

    fun disconnect() {
        remote?.let { SpotifyAppRemote.disconnect(it) }
        remote = null
    }
}

/** Spotify SDK error -> what the user should check. */
fun explainSpotifyError(e: Throwable?): String {
    val name = e?.javaClass?.simpleName ?: "Unknown"
    val msg = e?.message.orEmpty()
    val hint = when {
        name == "CouldNotFindSpotifyApp" -> "The Spotify app isn't installed (or isn't visible to this app)."
        name == "NotLoggedInException" -> "Open the Spotify app and log in."
        name == "UnsupportedFeatureVersionException" -> "Update the Spotify app."
        name == "OfflineModeException" -> "Spotify is in offline mode: turn it off."
        name == "TimeoutException" -> "Spotify never answered. Open the Spotify app, play any song, then try again."
        name == "UserNotAuthorizedException" || msg.contains("AUTHENTICATION", true) || msg.contains("INVALID_CLIENT", true) ->
            "Spotify refused this app. In the Spotify developer dashboard check: Android package com.gtaradio with " +
                "the right SHA-1, redirect URI gtaradio://callback, your account under User Management, " +
                "and that 'Android' is ticked under 'Which API/SDKs are you planning to use'."
        else -> "Unexpected Spotify error."
    }
    return "$hint\n\n[$name] $msg\nClient ID: ${BuildConfig.SPOTIFY_CLIENT_ID.take(6)}…"
}

private suspend fun <T> CallResult<T>.awaitResult(): T = suspendCancellableCoroutine { cont ->
    setResultCallback { if (cont.isActive) cont.resume(it) }
    setErrorCallback { if (cont.isActive) cont.resumeWithException(it) }
}

/** Plays the host's voice clips (local mp3 files) and suspends until each one finishes. */
class ClipPlayer(private val context: Context) {
    private var static: android.media.MediaPlayer? = null

    /** A short burst of radio static, like turning the dial between stations. Fire and forget. */
    fun tuningStatic() {
        runCatching {
            static?.release()
            static = android.media.MediaPlayer.create(
                context, R.raw.tuning_static,
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build(),
                0,
            )?.apply {
                setOnCompletionListener { it.release(); if (static === it) static = null }
                start()
            }
        }
    }
    private val exo = ExoPlayer.Builder(context)
        .setAudioAttributes(
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(),
            /* handleAudioFocus = */ true,
        )
        .build()

    suspend fun play(file: File) = suspendCancellableCoroutine { cont ->
        var started = false
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_BUFFERING || state == Player.STATE_READY) started = true
                if (started && (state == Player.STATE_ENDED || state == Player.STATE_IDLE)) finish()
            }

            override fun onPlayerError(error: PlaybackException) = finish()

            fun finish() {
                exo.removeListener(this)
                if (cont.isActive) cont.resume(Unit)
            }
        }
        exo.addListener(listener)
        exo.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
        exo.prepare()
        exo.play()
        cont.invokeOnCancellation {
            exo.removeListener(listener)
            exo.stop()
        }
    }

    fun pause() = exo.pause()
    fun resume() = exo.play()
    fun stop() = exo.stop()
    fun release() { static?.release(); static = null; exo.release() }
}
