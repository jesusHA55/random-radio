package com.gtaradio

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.LocalTime
import kotlin.random.Random

data class NowPlaying(val title: String, val subtitle: String)

/**
 * The radio "DJ brain" for one station at a time:
 *   [intro] -> song (Spotify) -> [outro] -> every few songs a break (ident / ad / news / portfolio / time-of-day)
 * Spotify is paused while the host talks, so the two never overlap.
 */
class StationEngine(
    private val scope: CoroutineScope,
    private val repo: ContentRepository,
    private val spotify: SpotifyController,
    private val clips: ClipPlayer,
    private val onUpdate: (NowPlaying) -> Unit,
) {
    private enum class Phase { IDLE, CLIP, SONG }

    private var job: Job? = null
    private var phase = Phase.IDLE
    private val paused = MutableStateFlow(false)
    private var skipSong = false
    private val recent = ArrayDeque<String>()
    var currentStationId: String? = null
        private set

    fun tune(station: Station) {
        job?.cancel()
        clips.stop()
        spotify.pause()
        clips.tuningStatic()
        paused.value = false
        currentStationId = station.id
        job = scope.launch { run(station) }
    }

    fun setPlaying(playing: Boolean) {
        paused.value = !playing
        when (phase) {
            Phase.CLIP -> if (playing) clips.resume() else clips.pause()
            Phase.SONG -> if (playing) spotify.resume() else spotify.pause()
            Phase.IDLE -> Unit
        }
    }

    /** Skip the current song or host segment. */
    fun skip() {
        when (phase) {
            Phase.CLIP -> clips.stop()
            Phase.SONG -> skipSong = true
            Phase.IDLE -> Unit
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        clips.stop()
        spotify.pause()
        phase = Phase.IDLE
        currentStationId = null
    }

    private suspend fun run(st: Station) {
        if (!spotify.connect()) {
            onUpdate(NowPlaying("Spotify not connected", "Open GTA Radio on your phone and tap Connect Spotify"))
            return
        }
        if (st.tracks.isEmpty()) {
            onUpdate(NowPlaying(st.name, "No tracks yet. Sync content in the app"))
            return
        }
        var deck = st.tracks.shuffled()
        var deckPos = 0
        var songsSinceBreak = 0
        var nextBreakAt = Random.nextInt(2, 5)

        // Tuning in, like flipping the dial in the game: you land in the middle of a song that was
        // "already playing", then the host IDs the station.
        val firstTrack = deck[deckPos++]
        playSong(st, firstTrack, startAtMs = (firstTrack.durationMs * Random.nextDouble(0.25, 0.65)).toLong())
        playClip(st, pick(st.pools["idents"]), "Station ID")

        while (scope.isActive) {
            if (deckPos >= deck.size) { deck = st.tracks.shuffled(); deckPos = 0 }
            val track = deck[deckPos++]

            if (track.intros.isNotEmpty()) {
                if (Random.nextFloat() < 0.6f) playClip(st, pick(track.intros), "Up next: ${track.name}")
            } else if (Random.nextFloat() < 0.5f) {
                // Big playlists: most songs have no lines of their own, so the host just riffs.
                playClip(st, pick(st.pools["quips"]), "On the mic")
            }
            playSong(st, track)
            if (Random.nextFloat() < 0.5f) playClip(st, pick(track.outros), "That was ${track.name}")

            if (++songsSinceBreak >= nextBreakAt) {
                playBreak(st)
                songsSinceBreak = 0
                nextBreakAt = Random.nextInt(2, 5)
            }
        }
    }

    private suspend fun playBreak(st: Station) {
        if (Random.nextFloat() < 0.5f) playClip(st, pick(st.pools["idents"]), "Station ID")
        val options = buildList {
            add("ads" to 30); add("news" to 25); add("portfolio" to 25); add(timeSlot() to 20); add("quips" to 15)
            add("weather" to 20)
        }.filter { (pool, _) -> !st.pools[pool].isNullOrEmpty() }
        if (options.isEmpty()) return
        repeat(if (Random.nextFloat() < 0.3f) 2 else 1) {
            val pool = weighted(options)
            val label = when (pool) {
                "ads" -> "Commercial break"; "news" -> "The news"; "portfolio" -> "Market update"
                "quips" -> "On the mic"; "weather" -> "Weather and traffic"; else -> "Talk"
            }
            playClip(st, pick(st.pools[pool]), label)
        }
    }

    private suspend fun playClip(st: Station, clip: Clip?, label: String) {
        val file = clip?.let { repo.fileFor(it) } ?: return
        paused.first { !it }
        phase = Phase.CLIP
        onUpdate(NowPlaying("${st.host}: $label", st.name))
        clips.play(file)
        phase = Phase.IDLE
    }

    private suspend fun playSong(st: Station, track: Track, startAtMs: Long = 0) {
        paused.first { !it }
        phase = Phase.SONG
        skipSong = false
        onUpdate(NowPlaying(track.name, "${track.artists} · ${st.name}"))
        runCatching { spotify.play(track.uri) }.onFailure { phase = Phase.IDLE; return }
        if (startAtMs > 0) runCatching { spotify.seekTo(startAtMs) }
        delay(1500)
        // Spotify may relink a track to a regional version with a different URI: follow what it actually plays.
        val playingUri = spotify.playerState()?.track?.uri ?: track.uri
        while (scope.isActive) {
            delay(400)
            if (skipSong) { spotify.pause(); break }
            if (paused.value) continue
            val ps = spotify.playerState() ?: break
            val t = ps.track ?: break
            if (t.uri != playingUri) break // song changed outside the radio, or Spotify moved on
            if (!ps.isPaused && t.duration - ps.playbackPosition <= 900) {
                spotify.pause() // stop before Spotify autoplays something else
                break
            }
        }
        phase = Phase.IDLE
    }

    private fun pick(pool: List<Clip>?): Clip? {
        if (pool.isNullOrEmpty()) return null
        val fresh = pool.filter { it.file !in recent }
        val clip = (fresh.ifEmpty { pool }).random()
        recent.addLast(clip.file)
        while (recent.size > 40) recent.removeFirst()
        return clip
    }

    private fun weighted(options: List<Pair<String, Int>>): String {
        var r = Random.nextInt(options.sumOf { it.second })
        for ((name, w) in options) { if (r < w) return name; r -= w }
        return options.last().first
    }

    private fun timeSlot(): String = when (LocalTime.now().hour) {
        in 5..11 -> "morning"
        in 12..17 -> "afternoon"
        in 18..22 -> "evening"
        else -> "night"
    }
}
