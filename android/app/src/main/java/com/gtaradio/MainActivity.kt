package com.gtaradio

import android.Manifest
import android.content.ComponentName
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.spotify.sdk.android.auth.AuthorizationClient
import com.spotify.sdk.android.auth.AuthorizationRequest
import com.spotify.sdk.android.auth.AuthorizationResponse
import kotlinx.coroutines.launch

/** Phone-side setup screen + a simple station picker (Android Auto uses RadioService directly). */
class MainActivity : AppCompatActivity() {
    private lateinit var prefs: Prefs
    private lateinit var repo: ContentRepository
    private lateinit var status: TextView
    private lateinit var nowPlaying: TextView
    private lateinit var stationList: LinearLayout
    // Step 2: once approved, check that App Remote can connect without showing anything.
    private val spotifyLogin = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val response = AuthorizationClient.getResponse(result.resultCode, result.data)
        when (response.type) {
            AuthorizationResponse.Type.CODE, AuthorizationResponse.Type.TOKEN -> {
                status.text = "Approved. Connecting to the Spotify app…"
                lifecycleScope.launch {
                    val sp = SpotifyController(applicationContext)
                    val ok = sp.connect(this@MainActivity, showAuth = false)
                    sp.disconnect()
                    status.text = if (ok) "Spotify connected ✔" else "Spotify connection failed.\n" + explainSpotifyError(sp.lastError)
                }
            }
            AuthorizationResponse.Type.ERROR ->
                status.text = "Spotify login error: ${response.error}\n\n" + explainSpotifyError(Exception("AUTHENTICATION: ${response.error}"))
            else -> status.text = "Spotify login was cancelled."
        }
    }

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private val controller: MediaController?
        get() = controllerFuture?.takeIf { it.isDone }?.get()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        repo = ContentRepository(this)
        SyncWorker.scheduleDaily(this)
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 40, 40, 40) }
        fun label(t: String) = TextView(this).apply { text = t; textSize = 13f }.also(col::addView)
        fun input(value: String, hint: String, secret: Boolean = false) = EditText(this).apply {
            setText(value); this.hint = hint; setSingleLine()
            if (secret) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }.also(col::addView)
        fun button(t: String, onClick: () -> Unit) = Button(this).apply { text = t; setOnClickListener { onClick() } }
            .also(col::addView)

        label("Content URL (folder that holds manifest.json)")
        val urlField = input(prefs.baseUrl, "https://…")
        label("Access token (optional)")
        val tokenField = input(prefs.token, "token", secret = true)

        button("Save & sync now") {
            prefs.baseUrl = urlField.text.toString()
            prefs.token = tokenField.text.toString()
            status.text = "Syncing…"
            lifecycleScope.launch {
                status.text = runCatching { repo.sync(prefs) }.getOrElse { "Sync failed: ${it.message}" }
                renderStations()
            }
        }
        button("Connect Spotify") {
            // Step 1: Spotify's permission screen, opened from this (foreground) activity.
            status.text = "Opening Spotify's permission screen…"
            val request = AuthorizationRequest.Builder(
                BuildConfig.SPOTIFY_CLIENT_ID, AuthorizationResponse.Type.CODE, BuildConfig.SPOTIFY_REDIRECT_URI,
            ).setScopes(arrayOf("app-remote-control")).build()
            spotifyLogin.launch(AuthorizationClient.createLoginActivityIntent(this, request))
        }
        status = label("").apply { setTextIsSelectable(true) }
        nowPlaying = label("").apply { textSize = 18f; setPadding(0, 30, 0, 10) }

        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(
            "⏮" to { controller?.seekToPreviousMediaItem() },
            "⏯" to { controller?.let { if (it.playWhenReady) it.pause() else it.play() } },
            "Skip" to { controller?.sendCustomCommand(RadioService.SKIP_COMMAND, Bundle.EMPTY) },
            "⏭" to { controller?.seekToNextMediaItem() },
        ).forEach { (t, action) -> controls.addView(Button(this).apply { text = t; setOnClickListener { action() } }) }
        col.addView(controls)

        stationList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also(col::addView)
        setContentView(ScrollView(this).apply { addView(col, MATCH_PARENT, WRAP_CONTENT) })
        renderStations()
    }

    override fun onStart() {
        super.onStart()
        val token = SessionToken(this, ComponentName(this, RadioService::class.java))
        controllerFuture = MediaController.Builder(this, token).buildAsync().also { f ->
            f.addListener({
                val c = f.get()
                c.addListener(object : Player.Listener {
                    override fun onMediaMetadataChanged(m: MediaMetadata) = showNowPlaying(m)
                })
                showNowPlaying(c.mediaMetadata)
            }, ContextCompat.getMainExecutor(this))
        }
    }

    override fun onStop() {
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        super.onStop()
    }

    private fun showNowPlaying(m: MediaMetadata) {
        nowPlaying.text = listOfNotNull(m.title, m.artist).joinToString("\n")
    }

    private fun renderStations() {
        stationList.removeAllViews()
        val stations = repo.stations()
        if (stations.isEmpty()) {
            stationList.addView(TextView(this).apply { text = "No stations yet: set the content URL and sync." })
        }
        for (st in stations) {
            stationList.addView(Button(this).apply {
                text = "${st.name}  ·  ${st.host}"
                setOnClickListener {
                    controller?.run {
                        setMediaItem(Library.station(st))
                        prepare()
                        play()
                    }
                }
            })
        }
    }
}
