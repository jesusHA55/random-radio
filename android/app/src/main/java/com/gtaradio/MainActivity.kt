package com.gtaradio

import android.Manifest
import android.content.ComponentName
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.spotify.sdk.android.auth.AuthorizationClient
import com.spotify.sdk.android.auth.AuthorizationRequest
import com.spotify.sdk.android.auth.AuthorizationResponse
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Phone screen: station picker + now playing + setup. Android Auto talks to RadioService directly. */
class MainActivity : ComponentActivity() {
    private lateinit var prefs: Prefs
    private lateinit var repo: ContentRepository

    private var ui by mutableStateOf(UiState())

    // Spotify step 1 is its permission screen (opened from this foreground activity);
    // step 2 checks that App Remote can then connect without showing anything.
    private val spotifyLogin = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val response = AuthorizationClient.getResponse(result.resultCode, result.data)
        when (response.type) {
            AuthorizationResponse.Type.CODE, AuthorizationResponse.Type.TOKEN -> {
                ui = ui.copy(spotifyStatus = "Approved. Connecting to the Spotify app…")
                lifecycleScope.launch { checkSpotify(reportFailure = true) }
            }
            AuthorizationResponse.Type.ERROR -> ui = ui.copy(
                spotifyBusy = false,
                spotifyStatus = "Spotify login error: ${response.error}\n\n" +
                    explainSpotifyError(Exception("AUTHENTICATION: ${response.error}")),
            )
            else -> ui = ui.copy(spotifyBusy = false, spotifyStatus = "Spotify login was cancelled.")
        }
    }

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private val controller: MediaController?
        get() = controllerFuture?.takeIf { it.isDone }?.let { f -> runCatching { f.get() }.getOrNull() }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        repo = ContentRepository(this)
        SyncWorker.scheduleDaily(this)
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)

        ui = UiState(
            baseUrl = prefs.baseUrl, token = prefs.token, syncStatus = prefs.lastSync,
            spotifyConnected = prefs.spotifyConnected, lastCrash = CrashLog.read(this),
        )
        loadStations()
        // Already approved in an earlier version? Check quietly instead of asking again.
        if (!prefs.spotifyConnected) lifecycleScope.launch { checkSpotify(reportFailure = false) }

        val actions = UiActions(
            tune = ::tune,
            playPause = {
                controller?.let {
                    if (it.playWhenReady) it.pause() else { it.prepare(); it.play() }
                }
            },
            skip = { controller?.sendCustomCommand(RadioService.SKIP_COMMAND, Bundle.EMPTY) },
            next = { controller?.run { seekToNextMediaItem(); play() } },
            previous = { controller?.run { seekToPreviousMediaItem(); play() } },
            sync = ::sync,
            connectSpotify = ::connectSpotify,
            clearCrash = { CrashLog.clear(this); ui = ui.copy(lastCrash = null) },
        )
        setContent { RadioTheme { RadioApp(ui, actions) } }
    }

    override fun onStart() {
        super.onStart()
        val token = SessionToken(this, ComponentName(this, RadioService::class.java))
        controllerFuture = MediaController.Builder(this, token).buildAsync().also { f ->
            f.addListener({
                val c = runCatching { f.get() }.getOrNull() ?: return@addListener
                c.addListener(object : Player.Listener {
                    override fun onEvents(player: Player, events: Player.Events) = showPlayer(player)
                })
                showPlayer(c)
            }, ContextCompat.getMainExecutor(this))
        }
    }

    override fun onStop() {
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        super.onStop()
    }

    private fun showPlayer(p: Player) {
        val m = p.mediaMetadata
        ui = ui.copy(
            currentId = p.currentMediaItem?.mediaId,
            title = m.title?.toString(),
            subtitle = m.artist?.toString(),
            playing = p.playWhenReady,
        )
    }

    private fun loadStations() {
        val stations = repo.stations()
        ui = ui.copy(
            stations = stations,
            contentDate = repo.manifest()?.date?.ifEmpty { null },
            logos = stations.mapNotNull { st -> repo.logoFile(st)?.let { st.id to it.path } }.toMap(),
        )
    }

    /**
     * Select a station from the player's own station list. (Don't use setMediaItem here: the controller
     * would assume a one-station playlist while the player keeps all of them, and Media3 crashes when
     * the player then reports station #3 of 1.)
     */
    private fun tune(st: Station) {
        val c = controller ?: return
        val i = indexOf(c, st.id)
        if (i == null) {
            // The player's list is older than the app's (just synced): refresh it, then try again.
            c.prepare()
            lifecycleScope.launch {
                delay(500)
                controller?.let { cc -> indexOf(cc, st.id)?.let { j -> cc.seekToDefaultPosition(j); cc.play() } }
            }
            return
        }
        if (i == c.currentMediaItemIndex && c.playWhenReady) return
        if (i != c.currentMediaItemIndex) c.seekToDefaultPosition(i)
        c.prepare()
        c.play()
    }

    private fun indexOf(c: Player, stationId: String): Int? =
        (0 until c.mediaItemCount).firstOrNull { c.getMediaItemAt(it).mediaId == stationId }

    private fun sync(url: String, token: String) {
        prefs.baseUrl = url
        prefs.token = token
        ui = ui.copy(baseUrl = prefs.baseUrl, token = prefs.token, syncing = true, syncStatus = "")
        lifecycleScope.launch {
            val msg = runCatching { repo.sync(prefs) }.getOrElse { "Sync failed: ${it.message}" }
            prefs.lastSync = msg
            ui = ui.copy(syncing = false, syncStatus = msg)
            loadStations()
            controller?.takeIf { !it.playWhenReady }?.prepare() // pick up new or renamed stations
        }
    }

    private fun connectSpotify() {
        ui = ui.copy(spotifyBusy = true, spotifyStatus = "Opening Spotify's permission screen…")
        val request = AuthorizationRequest.Builder(
            BuildConfig.SPOTIFY_CLIENT_ID, AuthorizationResponse.Type.CODE, BuildConfig.SPOTIFY_REDIRECT_URI,
        ).setScopes(arrayOf("app-remote-control")).build()
        spotifyLogin.launch(AuthorizationClient.createLoginActivityIntent(this, request))
    }

    private suspend fun checkSpotify(reportFailure: Boolean) {
        val sp = SpotifyController(applicationContext)
        val ok = sp.connect(this, showAuth = false)
        sp.disconnect()
        prefs.spotifyConnected = ok
        ui = when {
            ok -> ui.copy(spotifyConnected = true, spotifyBusy = false, spotifyStatus = "")
            reportFailure -> ui.copy(
                spotifyConnected = false, spotifyBusy = false,
                spotifyStatus = "Spotify connection failed.\n" + explainSpotifyError(sp.lastError),
            )
            else -> ui.copy(spotifyConnected = false, spotifyBusy = false)
        }
    }
}
