package com.gtaradio

import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

object Library {
    const val ROOT = "root"

    /** Asks Android Auto to show the stations as a grid of round logos instead of a text list. */
    val gridExtras: Bundle = Bundle().apply {
        putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
        putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
    }

    fun root(): MediaItem = MediaItem.Builder()
        .setMediaId(ROOT)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle("Stations")
                .setExtras(gridExtras)
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS)
                .build()
        ).build()

    fun station(st: Station, artwork: ByteArray? = null): MediaItem = MediaItem.Builder()
        .setMediaId(st.id)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(st.name)
                .setArtist(st.host)
                .setArtworkData(artwork, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                .setIsBrowsable(false)
                .setIsPlayable(true)
                .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION)
                .build()
        ).build()
}

/**
 * A "virtual" player for the media session. It plays nothing itself: it exposes the stations
 * as the playlist (next/previous = turn the dial) and forwards play/pause to the StationEngine,
 * which moves between Spotify and the host clips.
 */
@OptIn(UnstableApi::class)
class RadioPlayer(
    private val repo: ContentRepository,
    private val prefs: Prefs,
    private val engine: () -> StationEngine,
) : SimpleBasePlayer(Looper.getMainLooper()) {
    private var stations: List<Station> = repo.stations()
    private var index = stations.indexOfFirst { it.id == prefs.lastStation }.coerceAtLeast(0)
    private var playWhenReady = false
    private var now: NowPlaying? = null

    /** When the radio was paused (elapsedRealtime), or null while playing. */
    var pausedAt: Long? = null
        private set

    fun onNowPlaying(np: NowPlaying) {
        now = np
        invalidateState()
    }

    override fun getState(): State {
        val items = stations.mapIndexed { i, st ->
            val b = MediaItemData.Builder(st.id)
                .setMediaItem(Library.station(st, repo.logoBytes(st)))
                .setIsSeekable(false)
                .setIsDynamic(true)
                .setDurationUs(C.TIME_UNSET)
            val np = now
            if (i == index && np != null) {
                b.setMediaMetadata(
                    MediaMetadata.Builder().setTitle(np.title).setArtist(np.subtitle)
                        .setArtworkData(repo.logoBytes(st), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                        .setStation(st.name).setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION).build()
                )
            }
            b.build()
        }
        val commands = Player.Commands.Builder().addAll(
            Player.COMMAND_PLAY_PAUSE, Player.COMMAND_PREPARE, Player.COMMAND_STOP, Player.COMMAND_RELEASE,
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM, Player.COMMAND_SEEK_TO_MEDIA_ITEM,
            Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS,
            Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_TIMELINE, Player.COMMAND_GET_METADATA,
        ).build()
        val b = State.Builder()
            .setAvailableCommands(commands)
            .setPlayWhenReady(playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setRepeatMode(Player.REPEAT_MODE_ALL)
            .setPlaylist(items)
        if (items.isNotEmpty()) {
            b.setCurrentMediaItemIndex(index).setPlaybackState(Player.STATE_READY)
        } else {
            b.setPlaybackState(Player.STATE_IDLE)
        }
        return b.build()
    }

    private fun startCurrent() {
        val st = stations.getOrNull(index) ?: return
        prefs.lastStation = st.id
        now = NowPlaying(st.name, st.host)
        if (engine().currentStationId == st.id) engine().setPlaying(true) else engine().tune(st)
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        this.playWhenReady = playWhenReady
        pausedAt = if (playWhenReady) null else SystemClock.elapsedRealtime()
        if (playWhenReady) startCurrent() else engine().setPlaying(false)
        return Futures.immediateVoidFuture()
    }

    override fun handlePrepare(): ListenableFuture<*> {
        val currentId = stations.getOrNull(index)?.id ?: prefs.lastStation
        stations = repo.stations()
        index = stations.indexOfFirst { it.id == currentId }.coerceAtLeast(0)
        return Futures.immediateVoidFuture()
    }

    override fun handleSetMediaItems(
        mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long,
    ): ListenableFuture<*> {
        stations = repo.stations()
        val wanted = mediaItems.getOrNull(if (startIndex == C.INDEX_UNSET) 0 else startIndex)?.mediaId
        index = stations.indexOfFirst { it.id == wanted }.coerceAtLeast(0)
        if (playWhenReady) startCurrent()
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        if (mediaItemIndex in stations.indices && mediaItemIndex != index) {
            index = mediaItemIndex
            prefs.lastStation = stations[index].id
            now = null
            if (playWhenReady) startCurrent()
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        playWhenReady = false
        pausedAt = null
        engine().stop()
        return Futures.immediateVoidFuture()
    }

    override fun handleRelease(): ListenableFuture<*> {
        engine().stop()
        return Futures.immediateVoidFuture()
    }
}

class RadioService : MediaLibraryService() {
    // An error inside the station engine stops that station instead of crashing the app (and is recorded).
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, e ->
            android.util.Log.e("GtaRadio", "station engine error", e)
            CrashLog.record(applicationContext, e, "station engine error (app kept running)")
            if (::player.isInitialized) player.onNowPlaying(NowPlaying("Something went wrong", "Tap the station to retry"))
        },
    )
    private lateinit var repo: ContentRepository
    private lateinit var spotify: SpotifyController
    private lateinit var clips: ClipPlayer
    private lateinit var engine: StationEngine
    private lateinit var player: RadioPlayer
    private lateinit var session: MediaLibrarySession

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        repo = ContentRepository(this)
        spotify = SpotifyController(applicationContext)
        clips = ClipPlayer(this)
        player = RadioPlayer(repo, Prefs(this)) { engine }
        engine = StationEngine(scope, repo, spotify, clips) { player.onNowPlaying(it) }

        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val skipButton = CommandButton.Builder()
            .setDisplayName("Skip")
            .setIconResId(android.R.drawable.ic_media_ff)
            .setSessionCommand(SKIP_COMMAND)
            .build()
        session = MediaLibrarySession.Builder(this, player, Callback())
            .setSessionActivity(openApp)
            .setCustomLayout(ImmutableList.of(skipButton))
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession = session

    /**
     * Media3 lets Android close the service as soon as playback pauses, which loses the station and
     * its place. Stay in the foreground for a while after a pause so play resumes exactly where it was.
     */
    @OptIn(UnstableApi::class)
    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        val pausedAt = player.pausedAt
        val recentlyPaused = pausedAt != null && SystemClock.elapsedRealtime() - pausedAt < PAUSE_KEEP_ALIVE_MS
        super.onUpdateNotification(session, startInForegroundRequired || recentlyPaused)
        if (recentlyPaused) {
            keepAliveCheck?.cancel()
            keepAliveCheck = scope.launch {
                delay(PAUSE_KEEP_ALIVE_MS - (SystemClock.elapsedRealtime() - pausedAt!!) + 1_000)
                onUpdateNotification(session, false) // still paused: let Android manage the service again
            }
        }
    }
    private var keepAliveCheck: Job? = null

    override fun onDestroy() {
        engine.stop()
        session.release()
        player.release()
        clips.release()
        spotify.disconnect()
        scope.cancel()
        super.onDestroy()
    }

    private inner class Callback : MediaLibrarySession.Callback {
        @OptIn(UnstableApi::class)
        override fun onConnect(
            session: MediaSession, controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
                .add(SKIP_COMMAND).build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(commands)
                .build()
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> =
            Futures.immediateFuture(
                LibraryResult.ofItem(Library.root(), LibraryParams.Builder().setExtras(Library.gridExtras).build())
            )

        override fun onGetChildren(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String,
            page: Int, pageSize: Int, params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val items = if (parentId == Library.ROOT) repo.stations().map { Library.station(it, repo.logoBytes(it)) } else emptyList()
            return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
        }

        override fun onGetItem(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val st = repo.stations().firstOrNull { it.id == mediaId }
                ?: return Futures.immediateFuture(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE))
            return Futures.immediateFuture(LibraryResult.ofItem(Library.station(st, repo.logoBytes(st)), null))
        }

        // Android Auto / controllers send bare media IDs; resolve them to full station items.
        override fun onAddMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> {
            val byId = repo.stations().associateBy { it.id }
            // Never drop an item: an unknown ID (e.g. mid-sync) still resolves to something playable.
            val resolved = mediaItems.map { m -> byId[m.mediaId]?.let { Library.station(it, repo.logoBytes(it)) } ?: m }.toMutableList()
            return Futures.immediateFuture(resolved)
        }

        override fun onCustomCommand(
            session: MediaSession, controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand, args: Bundle,
        ): ListenableFuture<SessionResult> {
            if (customCommand.customAction == ACTION_SKIP) engine.skip()
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }
    }

    companion object {
        const val ACTION_SKIP = "com.gtaradio.SKIP"
        const val PAUSE_KEEP_ALIVE_MS = 15 * 60 * 1000L
        val SKIP_COMMAND = SessionCommand(ACTION_SKIP, Bundle.EMPTY)
    }
}
