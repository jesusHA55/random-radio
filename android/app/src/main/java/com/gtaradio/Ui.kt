package com.gtaradio

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.Dp
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.StartOffset
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.border
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs

// ---------------------------------------------------------------- state + actions

data class UiState(
    val stations: List<Station> = emptyList(),
    val contentDate: String? = null,
    val currentId: String? = null,
    val title: String? = null,
    val subtitle: String? = null,
    val playing: Boolean = false,
    val baseUrl: String = "",
    val token: String = "",
    val syncing: Boolean = false,
    val syncStatus: String = "",
    val spotifyConnected: Boolean = false,
    val spotifyBusy: Boolean = false,
    val spotifyStatus: String = "",
    val lastCrash: String? = null,
    val logos: Map<String, String> = emptyMap(), // station id -> local logo file
)

class UiActions(
    val tune: (Station) -> Unit,
    val playPause: () -> Unit,
    val skip: () -> Unit,
    val next: () -> Unit,
    val previous: () -> Unit,
    val sync: (url: String, token: String) -> Unit,
    val connectSpotify: () -> Unit,
    val clearCrash: () -> Unit,
)

// ---------------------------------------------------------------- look

private val Amber = Color(0xFFE8B44A)
private val Background = Color(0xFF0F0E14)
private val SurfaceColor = Color(0xFF1A1922)
private val SurfaceHigh = Color(0xFF24232E)

private val palette = listOf(
    Color(0xFFE8B44A), Color(0xFFC0563B), Color(0xFF8E7CF0), Color(0xFFF08A3C),
    Color(0xFF4FB3A6), Color(0xFF5B9BE6), Color(0xFFE06C9F), Color(0xFF9CC85B),
)

/** Each station gets its own colour, like the stations on the game's radio wheel. */
fun stationAccent(id: String): Color = when (id) {
    "capital" -> Color(0xFFE8B44A)
    "mercenary" -> Color(0xFFC0563B)
    "zero" -> Color(0xFF8E7CF0)
    "newwest" -> Color(0xFFF08A3C)
    "frank" -> Color(0xFF4FB3A6)
    "hyper" -> Color(0xFFE06C9F)
    "regal" -> Color(0xFFD04A6B)
    else -> palette[abs(id.hashCode()) % palette.size]
}

fun monogram(name: String): String =
    name.split(' ', ':', '-', '.').filter { w -> w.firstOrNull()?.isLetter() == true }
        .take(2).joinToString("") { it.first().uppercase() }.ifEmpty { "♪" }

@Composable
fun RadioTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Amber, onPrimary = Color.Black,
            background = Background, surface = SurfaceColor, surfaceVariant = SurfaceHigh,
            onBackground = Color(0xFFEDEBF2), onSurface = Color(0xFFEDEBF2), onSurfaceVariant = Color(0xFFA9A6B5),
        ),
        content = content,
    )
}

private fun icon(name: String, path: String): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
        .addPath(addPathNodes(path), fill = SolidColor(Color.White))
        .build()

private val PlayIcon = icon("Play", "M8,5v14l11,-7z")
private val PauseIcon = icon("Pause", "M6,19h4V5H6v14zM14,5v14h4V5h-4z")
private val NextIcon = icon("Next", "M6,18l8.5,-6L6,6v12zM16,6v12h2V6h-2z")
private val PreviousIcon = icon("Previous", "M6,6h2v12H6zM9.5,12l8.5,6V6z")
private val SkipIcon = icon("Skip", "M4,18l8.5,-6L4,6v12zM13,6v12l8.5,-6L13,6z")

// ---------------------------------------------------------------- screens

@Composable
fun RadioApp(s: UiState, a: UiActions) {
    var showSettings by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = showSettings) { showSettings = false }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        AnimatedContent(
            targetState = showSettings,
            transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(120)) },
            label = "screen",
        ) { settings ->
            if (settings) SettingsScreen(s, a, onBack = { showSettings = false })
            else HomeScreen(s, a, onSettings = { showSettings = true })
        }
    }
}

@Composable
private fun HomeScreen(s: UiState, a: UiActions, onSettings: () -> Unit) {
    val current = s.stations.firstOrNull { it.id == s.currentId }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 104.dp),
        modifier = Modifier.fillMaxSize().systemBarsPadding(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) { Header(s, onSettings) }
        if (s.lastCrash != null) item(span = { GridItemSpan(maxLineSpan) }) {
            Card(
                onClick = onSettings,
                colors = CardDefaults.cardColors(containerColor = Color(0xFF3A1F24)),
            ) {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    Text("The app crashed last time", style = MaterialTheme.typography.titleSmall)
                    Hint("Tap to see the details in Settings, then copy them to Claude.")
                }
            }
        }
        if (s.stations.isEmpty() || !s.spotifyConnected) item(span = { GridItemSpan(maxLineSpan) }) { SetupCard(s, a, onSettings) }
        if (s.stations.isNotEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) { NowPlayingCard(s, current, a) }
            item(span = { GridItemSpan(maxLineSpan) }) {
                Text(
                    "Stations", style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(top = 8.dp, start = 4.dp),
                )
            }
            items(s.stations, key = { it.id }) { st ->
                StationTile(st, s.logos[st.id], selected = st.id == s.currentId, onAir = s.playing && st.id == s.currentId) {
                    a.tune(st)
                }
            }
        }
    }
}

@Composable
private fun Header(s: UiState, onSettings: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("GTA Radio", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Text(
                if (s.stations.isEmpty()) "Not set up yet"
                else "${s.stations.size} stations" + (s.contentDate?.let { " · hosts updated $it" } ?: ""),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = onSettings) { Icon(Icons.Filled.Settings, contentDescription = "Settings") }
    }
}

@Composable
private fun SetupCard(s: UiState, a: UiActions, onSettings: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("Get started", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            SetupStep(
                number = 1, title = "Get the stations",
                detail = "Your hosts' voices, downloaded from the Pi",
                done = s.stations.isNotEmpty(), action = "Set up", onAction = onSettings,
            )
            SetupStep(
                number = 2, title = "Connect Spotify",
                detail = "Needs the Spotify app, logged in with Premium",
                done = s.spotifyConnected, action = "Connect", busy = s.spotifyBusy, onAction = a.connectSpotify,
            )
            if (s.spotifyStatus.isNotEmpty() && !s.spotifyConnected) {
                SelectionContainer {
                    Text(s.spotifyStatus, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun SetupStep(
    number: Int, title: String, detail: String, done: Boolean, action: String,
    busy: Boolean = false, onAction: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(32.dp).clip(CircleShape)
                .background(if (done) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            if (done) Icon(Icons.Filled.CheckCircle, null, tint = Color.Black, modifier = Modifier.size(20.dp))
            else Text("$number", fontWeight = FontWeight.Bold)
        }
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (!done) {
            Button(onClick = onAction, enabled = !busy) {
                if (busy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp) else Text(action)
            }
        }
    }
}

@Composable
private fun NowPlayingCard(s: UiState, current: Station?, a: UiActions) {
    val accent by animateColorAsState(current?.let { stationAccent(it.id) } ?: Amber, tween(500), label = "accent")
    val surface = MaterialTheme.colorScheme.surface
    Card(colors = CardDefaults.cardColors(containerColor = surface)) {
        Box(
            Modifier.fillMaxWidth()
                .background(Brush.verticalGradient(listOf(accent.copy(alpha = 0.42f), surface)))
                .padding(20.dp),
        ) {
            Column(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (current != null) {
                        StationBadge(current, s.logos[current.id], 44.dp)
                        Spacer(Modifier.width(12.dp))
                    }
                    Text(
                        (current?.name ?: "Off air").uppercase(),
                        style = MaterialTheme.typography.labelLarge, color = accent,
                        fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                    )
                    if (s.playing && current != null) EqualizerBars(accent)
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    when {
                        current == null -> "Pick a station"
                        !s.playing -> current.name
                        else -> s.title ?: current.name
                    },
                    style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    when {
                        current == null -> "Tap a station below, or press play"
                        !s.playing -> "Paused · ${current.host}"
                        else -> s.subtitle ?: current.host
                    },
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(18.dp))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = a.previous, modifier = Modifier.size(56.dp)) {
                        Icon(PreviousIcon, "Previous station", Modifier.size(32.dp))
                    }
                    FilledIconButton(
                        onClick = a.playPause, modifier = Modifier.size(76.dp),
                        colors = IconButtonDefaults.filledIconButtonColors(containerColor = accent, contentColor = Color.Black),
                    ) {
                        Icon(if (s.playing) PauseIcon else PlayIcon, if (s.playing) "Pause" else "Play", Modifier.size(40.dp))
                    }
                    IconButton(onClick = a.next, modifier = Modifier.size(56.dp)) {
                        Icon(NextIcon, "Next station", Modifier.size(32.dp))
                    }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = a.skip, enabled = s.playing,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                ) {
                    Icon(SkipIcon, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Skip this bit")
                }
            }
        }
    }
}

/** One station in the grid: its logo, a ring in the station colour when tuned in, and its name. */
@Composable
private fun StationTile(st: Station, logo: String?, selected: Boolean, onAir: Boolean, onClick: () -> Unit) {
    val accent = stationAccent(st.id)
    val container by animateColorAsState(
        if (selected) accent.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surface, tween(300), label = "tile",
    )
    val ring by animateColorAsState(if (selected) accent else Color.Transparent, tween(300), label = "ring")
    Card(onClick = onClick, colors = CardDefaults.cardColors(containerColor = container)) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(contentAlignment = Alignment.BottomEnd) {
                Box(Modifier.border(3.dp, ring, CircleShape).padding(5.dp)) { StationBadge(st, logo, 72.dp) }
                if (onAir) {
                    Box(
                        Modifier.clip(RoundedCornerShape(8.dp)).background(Color(0xE6101014)).padding(4.dp),
                    ) { EqualizerBars(accent) }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                st.name, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center,
                maxLines = 2, overflow = TextOverflow.Ellipsis, minLines = 2,
            )
            Text(
                if (selected && !onAir) "PAUSED" else st.host,
                style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center,
                color = if (selected && !onAir) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** The station's round logo from the Pi, or its initials in the station colour until one is downloaded. */
@Composable
fun StationBadge(st: Station, logoPath: String?, size: Dp) {
    val bitmap = remember(logoPath) {
        logoPath?.let { runCatching { BitmapFactory.decodeFile(it)?.asImageBitmap() }.getOrNull() }
    }
    if (bitmap != null) {
        Image(bitmap, contentDescription = null, modifier = Modifier.size(size).clip(CircleShape))
    } else {
        Box(
            Modifier.size(size).clip(CircleShape).background(stationAccent(st.id)),
            contentAlignment = Alignment.Center,
        ) {
            Text(monogram(st.name), color = Color.Black, fontWeight = FontWeight.Black, fontSize = (size.value * 0.34f).sp)
        }
    }
}

@Composable
private fun EqualizerBars(color: Color) {
    val t = rememberInfiniteTransition(label = "eq")
    Row(
        Modifier.height(18.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        listOf(0, 150, 300).forEach { offset ->
            val h by t.animateFloat(
                initialValue = 0.25f, targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    tween(420, easing = LinearEasing), RepeatMode.Reverse, StartOffset(offset),
                ),
                label = "bar",
            )
            Box(Modifier.width(4.dp).fillMaxHeight(h).clip(RoundedCornerShape(2.dp)).background(color))
        }
    }
}

@Composable
private fun SettingsScreen(s: UiState, a: UiActions, onBack: () -> Unit) {
    var url by rememberSaveable { mutableStateOf(s.baseUrl) }
    var token by rememberSaveable { mutableStateOf(s.token) }
    Column(
        Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            Text("Settings", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
        }

        SettingsSection("Stations") {
            OutlinedTextField(
                value = url, onValueChange = { url = it }, singleLine = true,
                label = { Text("Content URL") }, placeholder = { Text("https://…/radio") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = token, onValueChange = { token = it }, singleLine = true,
                label = { Text("Access token (optional)") },
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
            Button(onClick = { a.sync(url, token) }, enabled = !s.syncing, modifier = Modifier.fillMaxWidth()) {
                if (s.syncing) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Color.Black)
                    Spacer(Modifier.width(10.dp))
                    Text("Syncing…")
                } else {
                    Icon(Icons.Filled.Refresh, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(10.dp))
                    Text("Save & sync now")
                }
            }
            if (s.syncStatus.isNotEmpty()) Hint(s.syncStatus)
            Hint("New host lines download automatically once a day.")
        }

        SettingsSection("Spotify") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(10.dp).clip(CircleShape)
                        .background(if (s.spotifyConnected) Color(0xFF4CC27A) else Color(0xFF8A8796)),
                )
                Spacer(Modifier.width(10.dp))
                Text(if (s.spotifyConnected) "Connected" else "Not connected")
            }
            Button(
                onClick = a.connectSpotify, enabled = !s.spotifyBusy, modifier = Modifier.fillMaxWidth(),
                colors = if (s.spotifyConnected) ButtonDefaults.filledTonalButtonColors() else ButtonDefaults.buttonColors(),
            ) {
                if (s.spotifyBusy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else Text(if (s.spotifyConnected) "Reconnect Spotify" else "Connect Spotify")
            }
            if (s.spotifyStatus.isNotEmpty()) SelectionContainer { Hint(s.spotifyStatus) }
            Hint("Needs the Spotify app installed and logged in with a Premium account.")
        }

        if (s.lastCrash != null) {
            val clipboard = LocalClipboardManager.current
            SettingsSection("Last crash") {
                SelectionContainer {
                    Text(
                        s.lastCrash.take(3000), fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = { clipboard.setText(AnnotatedString(s.lastCrash)) }) { Text("Copy") }
                    OutlinedButton(onClick = a.clearCrash) { Text("Clear") }
                }
            }
        }

        SettingsSection("Android Auto") {
            Hint(
                "GTA Radio shows up in Android Auto's app list. Next/previous switch stations; " +
                    "Skip skips the current song or the host's bit.",
            )
        }

        Text(
            "GTA Radio ${BuildConfig.VERSION_NAME}",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 4.dp),
        )
    }
}

@Composable
private fun SettingsSection(title: String, content: @Composable () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

@Composable
private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
