package com.gtaradio

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

// ---- Manifest model (mirrors generator/dist/manifest.json) ----

data class Clip(val file: String, val text: String)
data class Track(
    val uri: String, val name: String, val artists: String, val durationMs: Long,
    val intros: List<Clip>, val outros: List<Clip>,
)
data class Station(
    val id: String, val name: String, val host: String,
    val tracks: List<Track>, val pools: Map<String, List<Clip>>,
    val logo: String? = null, // e.g. "logos/capital-1a2b3c.png"
)
data class RadioManifest(val date: String, val stations: List<Station>) {
    fun allClips(): List<Clip> = stations.flatMap { st ->
        st.tracks.flatMap { it.intros + it.outros } + st.pools.values.flatten()
    }

    /** Every file the phone needs: voice clips and station logos. */
    fun allFiles(): Set<String> = allClips().map { it.file }.toSet() + stations.mapNotNull { it.logo }

    companion object {
        fun parse(json: String): RadioManifest {
            val root = JSONObject(json)
            fun clips(o: JSONObject, key: String): List<Clip> {
                val arr = o.optJSONArray(key) ?: return emptyList()
                return List(arr.length()) { i ->
                    arr.getJSONObject(i).let { Clip(it.getString("file"), it.optString("text")) }
                }
            }
            val stations = root.getJSONArray("stations").let { arr ->
                List(arr.length()) { i ->
                    val s = arr.getJSONObject(i)
                    val tracks = s.getJSONArray("tracks").let { ta ->
                        List(ta.length()) { j ->
                            val t = ta.getJSONObject(j)
                            Track(
                                t.getString("uri"), t.getString("name"), t.getString("artists"),
                                t.getLong("duration_ms"), clips(t, "intros"), clips(t, "outros"),
                            )
                        }
                    }
                    val poolsObj = s.getJSONObject("pools")
                    val pools = poolsObj.keys().asSequence().associateWith { clips(poolsObj, it) }
                    Station(
                        s.getString("id"), s.getString("name"), s.getString("host"), tracks, pools,
                        s.optString("logo").takeIf { it.isNotEmpty() && it != "null" },
                    )
                }
            }
            return RadioManifest(root.optString("date"), stations)
        }
    }
}

// ---- Settings ----

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("gtaradio", Context.MODE_PRIVATE)
    var baseUrl: String
        get() = sp.getString("baseUrl", "") ?: ""
        set(v) = sp.edit().putString("baseUrl", v.trim().trimEnd('/')).apply()
    var token: String
        get() = sp.getString("token", "") ?: ""
        set(v) = sp.edit().putString("token", v.trim()).apply()
    var spotifyConnected: Boolean
        get() = sp.getBoolean("spotifyConnected", false)
        set(v) = sp.edit().putBoolean("spotifyConnected", v).apply()
    var lastSync: String
        get() = sp.getString("lastSync", "") ?: ""
        set(v) = sp.edit().putString("lastSync", v).apply()
    /** The station you were last on, so the radio comes back to it even after Android closes it. */
    var lastStation: String
        get() = sp.getString("lastStation", "") ?: ""
        set(v) = sp.edit().putString("lastStation", v).apply()
}

// ---- Download + local storage of the daily content pack ----

class ContentRepository(private val context: Context) {
    private val root = File(context.filesDir, "radio").apply { mkdirs() }
    private val manifestFile = File(root, "manifest.json")

    private companion object {
        val lock = Any()
        val logoCache = HashMap<String, ByteArray>()
        var cached: RadioManifest? = null
        var cachedStamp: Pair<Long, Long>? = null
    }

    /** Parsed once per version of the file (the app and the radio service both ask for it a lot). */
    fun manifest(): RadioManifest? = synchronized(lock) {
        if (!manifestFile.exists()) return null
        val stamp = manifestFile.lastModified() to manifestFile.length()
        if (stamp != cachedStamp) {
            // Keep the last good copy if the file can't be read for some reason.
            runCatching { RadioManifest.parse(manifestFile.readText()) }.getOrNull()?.let { cached = it }
            cachedStamp = stamp
        }
        cached
    }

    fun stations(): List<Station> = manifest()?.stations.orEmpty()

    /** The station's logo file, if it has one and it's been downloaded. */
    fun logoFile(st: Station): File? = st.logo?.let { fileFor(Clip(it, "")) }

    /** Logo bytes for Android Auto artwork (cached: the player asks for them a lot). */
    fun logoBytes(st: Station): ByteArray? {
        val f = logoFile(st) ?: return null
        return synchronized(lock) { logoCache.getOrPut(f.path) { f.readBytes() } }
    }

    /** Returns null if the file is missing or would resolve outside the content folder. */
    fun fileFor(clip: Clip): File? {
        val f = File(root, clip.file).canonicalFile
        return if (f.path.startsWith(root.canonicalPath + File.separator) && f.exists() && f.length() > 0) f else null
    }

    suspend fun sync(prefs: Prefs): String = withContext(Dispatchers.IO) {
        val base = prefs.baseUrl
        require(base.startsWith("https://") || base.startsWith("http://")) { "Set a content URL first" }
        val json = fetch("$base/manifest.json", prefs.token).decodeToString()
        val manifest = RadioManifest.parse(json)

        var downloaded = 0
        val wanted = manifest.allFiles()
        for (path in wanted) {
            val dest = File(root, path).canonicalFile
            if (!dest.path.startsWith(root.canonicalPath + File.separator)) continue
            if (dest.exists() && dest.length() > 0) continue
            dest.parentFile?.mkdirs()
            val tmp = File(dest.path + ".part")
            tmp.writeBytes(fetch("$base/$path", prefs.token))
            tmp.renameTo(dest)
            downloaded++
        }
        // Atomic swap: readers never see a half-written station list.
        val tmpManifest = File(root, "manifest.json.part").apply { writeText(json) }
        synchronized(lock) { tmpManifest.renameTo(manifestFile) }

        // Remove clips and logos that are no longer referenced.
        for (dir in listOf("audio", "logos")) {
            File(root, dir).listFiles()?.forEach { f ->
                if ("$dir/${f.name}" !in wanted) f.delete()
            }
        }
        "Synced ${manifest.date}: ${manifest.stations.size} stations, $downloaded new clips"
    }

    private fun fetch(url: String, token: String): ByteArray {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 60_000
        if (token.isNotEmpty()) conn.setRequestProperty("Authorization", "Bearer $token")
        try {
            if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode} for $url")
            return conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }
}

class SyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = try {
        ContentRepository(applicationContext).sync(Prefs(applicationContext))
        Result.success()
    } catch (e: Exception) {
        Result.retry()
    }

    companion object {
        private val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        fun scheduleDaily(context: Context) {
            val req = PeriodicWorkRequestBuilder<SyncWorker>(24, TimeUnit.HOURS).setConstraints(constraints).build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork("daily-sync", ExistingPeriodicWorkPolicy.KEEP, req)
        }

        fun syncNow(context: Context) {
            val req = OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(constraints).build()
            WorkManager.getInstance(context).enqueueUniqueWork("sync-now", ExistingWorkPolicy.REPLACE, req)
        }
    }
}
