@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.luminaflex.ui.components.session

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.luminaflex.engine.protocol.PixelFormat
import com.luminaflex.engine.protocol.VideoFrame
import com.luminaflex.ui.components.OmarchyTextButton
import com.luminaflex.ui.platform.LrecTimedVideoFrame
import com.luminaflex.ui.platform.SessionRecording
import com.luminaflex.ui.platform.SessionRecordingLrecReader
import com.luminaflex.ui.platform.rememberLuminaSafePadding
import com.luminaflex.ui.render.VideoFrameRenderer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private val PLAYBACK_SPEEDS = listOf(0.5f, 1f, 2f, 4f)

/**
 * Full-screen modal that plays back a finished session recording.
 *
 * Recordings are stored as a sequence of encoded frames (LREC format). This player
 * decodes them on a background thread, then drives playback through the existing
 * [VideoFrameRenderer] — advancing one frame at a time at the recorded inter-frame
 * cadence, scaled by the selected speed. The timeline scrubber, play/pause, and
 * 0.5×/1×/2×/4× speed controls operate on the same decoded frame list.
 *
 * @param recordingDir Absolute path to the recording directory (`video.lrec`).
 * @param title Optional label shown in the player header.
 * @param onDismiss Called when the user closes the player.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionRecordingPlayer(recordingDir: String, onDismiss: () -> Unit, title: String = "Session recording") {
    val safePadding = rememberLuminaSafePadding()
    var frames by remember { mutableStateOf<List<LrecTimedVideoFrame>?>(null) }
    var framesLoaded by remember { mutableStateOf(false) }

    // Decode frames off the UI thread once per recording.
    LaunchedEffect(recordingDir) {
        framesLoaded = false
        val decoded =
            withContext(Dispatchers.Default) {
                SessionRecordingLrecReader.readTimedVideoFrames(recordingDir)
            }
        frames = decoded
        framesLoaded = true
    }

    Surface(
        modifier = Modifier.fillMaxSize().padding(safePadding),
        color = MaterialTheme.colorScheme.background,
    ) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                TopAppBar(
                    title = { Text(title, maxLines = 1) },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Rounded.Close, contentDescription = "Close")
                        }
                    },
                )
            },
        ) { padding ->
            Box(
                modifier =
                Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    !framesLoaded -> LoadingState()
                    frames == null -> ErrorState(message = "This recording could not be read.")
                    frames.isNullOrEmpty() -> ErrorState(message = "This recording has no video frames.")
                    else -> PlayerBody(frames = frames!!, modifier = Modifier.fillMaxSize())
                }
            }
        }
    }
}

@Composable
private fun PlayerBody(frames: List<LrecTimedVideoFrame>, modifier: Modifier = Modifier) {
    val renderer = remember { VideoFrameRenderer() }
    var currentIndex by remember(frames) { mutableIntStateOf(0) }
    var isPlaying by remember(frames) { mutableStateOf(false) }
    var speed by remember { mutableFloatStateOf(1f) }
    val lastIndex = frames.lastIndex

    // Reset to the start when a new recording loads.
    LaunchedEffect(frames) {
        currentIndex = 0
        isPlaying = false
    }

    // Frame-accurate playback clock: when playing, wait for the next frame's
    // recorded interval (scaled by speed), then advance. Re-launches on every
    // index/speed change so seeking and speed changes take effect immediately.
    LaunchedEffect(isPlaying, speed, currentIndex, frames) {
        if (!isPlaying) return@LaunchedEffect
        if (currentIndex >= lastIndex) {
            isPlaying = false
            return@LaunchedEffect
        }
        val current = frames[currentIndex]
        val next = frames[currentIndex + 1]
        val intervalMs =
            (
                (next.timestampUs - current.timestampUs)
                    .coerceAtLeast(0L) / 1000.0 / speed
                ).toLong().coerceAtLeast(1L)
        kotlinx.coroutines.delay(intervalMs)
        currentIndex += 1
    }

    val bitmap by remember(frames) {
        derivedStateOf {
            val f = frames.getOrNull(currentIndex) ?: return@derivedStateOf null
            renderer.render(
                VideoFrame(
                    width = f.width,
                    height = f.height,
                    timestampUs = f.timestampUs,
                    data = f.rgba,
                    stride = f.width * 4,
                    format = PixelFormat.RGBA,
                ),
            )
        }
    }

    Column(modifier = modifier.padding(16.dp)) {
        Box(
            modifier =
            Modifier
                .fillMaxWidth()
                .weight(1f),
            contentAlignment = Alignment.Center,
        ) {
            val bmp = bitmap
            if (bmp != null) {
                Surface(
                    color = Color.Black,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Image(
                        bitmap = bmp,
                        contentDescription = "Recorded frame ${currentIndex + 1} of ${frames.size}",
                        modifier = Modifier.fillMaxWidth(),
                        contentScale = ContentScale.Fit,
                    )
                }
            } else {
                Text(
                    text = "No frame",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(modifier = Modifier.height(16.dp))
        Controls(
            currentIndex = currentIndex,
            lastIndex = lastIndex,
            currentTimestampUs = frames[currentIndex].timestampUs,
            totalTimestampUs = frames.last().timestampUs,
            isPlaying = isPlaying,
            speed = speed,
            onSeek = { index ->
                isPlaying = false
                currentIndex = index.coerceIn(0, lastIndex)
            },
            onTogglePlay = {
                if (currentIndex >= lastIndex) currentIndex = 0
                isPlaying = !isPlaying
            },
            onSpeedChanged = { speed = it },
        )
    }
}

@Composable
private fun Controls(
    currentIndex: Int,
    lastIndex: Int,
    currentTimestampUs: Long,
    totalTimestampUs: Long,
    isPlaying: Boolean,
    speed: Float,
    onSeek: (Int) -> Unit,
    onTogglePlay: () -> Unit,
    onSpeedChanged: (Float) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = formatTimestamp(currentTimestampUs),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = formatTimestamp(totalTimestampUs),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Slider(
            value = currentIndex.toFloat(),
            onValueChange = { onSeek(it.roundToInt()) },
            valueRange = 0f..lastIndex.toFloat().coerceAtLeast(1f),
            colors =
            SliderDefaults.colors(
                thumbColor = MaterialTheme.colorScheme.primary,
                activeTrackColor = MaterialTheme.colorScheme.primary,
            ),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Play / pause / replay.
            Surface(
                shape = RoundedCornerShape(4.dp),
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(56.dp),
            ) {
                IconButton(onClick = onTogglePlay, modifier = Modifier.fillMaxSize()) {
                    val icon =
                        when {
                            isPlaying -> Icons.Rounded.Pause
                            currentIndex >= lastIndex -> Icons.Rounded.Replay
                            else -> Icons.Rounded.PlayArrow
                        }
                    Icon(
                        imageVector = icon,
                        contentDescription = if (isPlaying) "Pause" else "Play",
                        tint = MaterialTheme.colorScheme.onPrimary,
                    )
                }
            }
            // Speed selector.
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                PLAYBACK_SPEEDS.forEach { value ->
                    FilterChip(
                        selected = speed == value,
                        onClick = { onSpeedChanged(value) },
                        label = {
                            Text(
                                text = speedLabel(value),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        },
                    )
                }
            }
        }
    }
}

/**
 * Home-screen entry point for the recordings library. A filled card showing the
 * recording count; tapping opens [SessionRecordingsSheet]. Render it only when
 * [recordings] is non-empty so it never adds noise to a fresh install.
 */
@Composable
fun RecordingsHomeEntry(recordings: List<SessionRecording>, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        onClick = onOpen,
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier =
            Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(4.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.size(40.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.VideoLibrary,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Recordings",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                val count = recordings.size
                Text(
                    text = if (count == 1) "1 saved recording" else "$count saved recordings",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                imageVector = Icons.Rounded.PlayArrow,
                contentDescription = "Open recordings",
                tint = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun LoadingState() {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "Loading recording…",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ErrorState(message: String) {
    Text(
        text = message,
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
    )
}

/**
 * Bottom sheet that lists saved session recordings and lets the user open one in
 * [SessionRecordingPlayer]. Shown from the Home "Recordings" section.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionRecordingsSheet(
    visible: Boolean,
    recordings: List<SessionRecording>,
    onPlay: (SessionRecording) -> Unit,
    onDismiss: () -> Unit,
) {
    if (!visible) return
    ModalBottomSheet(
        shape = RoundedCornerShape(4.dp),
        tonalElevation = 0.dp,
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        dragHandle = { OmarchyTextButton(onClick = onDismiss) { Text("Close") } },
    ) {
        Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
            Text(
                text = "Recordings",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            if (recordings.isEmpty()) {
                Text(
                    text = "No saved recordings yet. Record a session to see it here.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 24.dp),
                )
            } else {
                LazyColumn(modifier = Modifier.fillMaxWidth()) {
                    items(recordings, key = { it.dir }) { recording ->
                        RecordingRow(recording = recording, onClick = { onPlay(recording) })
                    }
                }
            }
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun RecordingRow(recording: SessionRecording, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        color = Color.Transparent,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(4.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.size(40.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.VideoLibrary,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
            Text(
                text = recording.name,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f),
            )
            Icon(
                imageVector = Icons.Rounded.PlayArrow,
                contentDescription = "Play",
                tint = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

private fun speedLabel(value: Float): String = if (value == 1f) "1×" else "${value.toString().removeSuffix(".0")}×"

/** Formats a microsecond timestamp as `M:SS`. */
private fun formatTimestamp(totalUs: Long): String {
    val totalSeconds = (totalUs / 1_000_000).coerceAtLeast(0L)
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return "$minutes:${seconds.toString().padStart(2, '0')}"
}
