@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.lumina.ui.components.session

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.engine.protocol.PixelFormat
import com.lumina.engine.protocol.VideoFrame
import com.lumina.ui.components.LuminaChip
import com.lumina.ui.components.LuminaChoiceDivider
import com.lumina.ui.components.LuminaChoiceGroup
import com.lumina.ui.components.LuminaChoiceRow
import com.lumina.ui.components.LuminaDialogText
import com.lumina.ui.components.LuminaToolSheet
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.platform.LrecFrameIndex
import com.lumina.ui.platform.LrecTimedVideoFrame
import com.lumina.ui.platform.SessionRecording
import com.lumina.ui.platform.SessionRecordingLrecReader
import com.lumina.ui.platform.rememberLuminaSafePadding
import com.lumina.ui.render.VideoFrameRenderer
import com.lumina.ui.res.*
import com.lumina.ui.text.fill
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

private val PLAYBACK_SPEEDS = listOf(0.5f, 1f, 2f, 4f)

/**
 * Full-screen modal that plays back a finished session recording.
 *
 * Recordings are stored as a sequence of raw frames (LREC format). This player
 * indexes their headers and reads only the visible frame on a background thread, then drives playback through the existing
 * [VideoFrameRenderer] — advancing one frame at a time at the recorded inter-frame
 * cadence, scaled by the selected speed. The timeline scrubber, play/pause, and
 * 0.5×/1×/2×/4× speed controls operate on the same lightweight frame index.
 *
 * @param recordingDir Absolute path to the recording directory (`video.lrec`).
 * @param title Optional label shown in the player header.
 * @param onDismiss Called when the user closes the player.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionRecordingPlayer(recordingDir: String, onDismiss: () -> Unit, title: String = stringResource(Res.string.sui_session_recording)) {
    val safePadding = rememberLuminaSafePadding()
    var frames by remember { mutableStateOf<List<LrecFrameIndex>?>(null) }
    var framesLoaded by remember { mutableStateOf(false) }

    // Index headers off the UI thread without retaining the recorded pixel payloads.
    LaunchedEffect(recordingDir) {
        framesLoaded = false
        val decoded =
            withContext(Dispatchers.Default) {
                SessionRecordingLrecReader.indexVideoFrames(recordingDir)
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
                            Icon(
                                com.lumina.ui.components.home.OmarchyHomeIcons.Close,
                                contentDescription = stringResource(Res.string.close),
                            )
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
                    frames == null -> ErrorState(message = stringResource(Res.string.ui_this_recording_could_not_be_read_d2a483))
                    frames.isNullOrEmpty() -> ErrorState(message = stringResource(Res.string.ui_this_recording_has_no_video_frames_ec161d))
                    else -> PlayerBody(recordingDir = recordingDir, frames = frames!!, modifier = Modifier.fillMaxSize())
                }
            }
        }
    }
}

@Composable
private fun PlayerBody(recordingDir: String, frames: List<LrecFrameIndex>, modifier: Modifier = Modifier) {
    val l10nRecordedFrameOf = stringResource(Res.string.session_recorded_frame_of)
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

    var currentFrame by remember(recordingDir) { mutableStateOf<LrecTimedVideoFrame?>(null) }
    LaunchedEffect(recordingDir, frames, currentIndex) {
        currentFrame = withContext(Dispatchers.Default) {
            SessionRecordingLrecReader.readIndexedVideoFrame(recordingDir, frames[currentIndex])
        }
    }

    val bitmap by remember(frames) {
        derivedStateOf {
            val f = currentFrame ?: return@derivedStateOf null
            renderer.render(
                VideoFrame(
                    width = f.width,
                    height = f.height,
                    timestampUs = f.timestampUs,
                    data = f.rgba,
                    stride = f.width * 4,
                    format = PixelFormat.RGBA,
                ),
            )?.bitmap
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
                        contentDescription = l10nRecordedFrameOf.fill(currentIndex + 1, frames.size),
                        modifier = Modifier.fillMaxWidth(),
                        contentScale = ContentScale.Fit,
                    )
                }
            } else {
                Text(
                    text = stringResource(Res.string.ui_no_frame_dcac07),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(modifier = Modifier.height(16.dp))
        Controls(
            currentIndex = currentIndex,
            lastIndex = lastIndex,
            currentTimestampUs = frames[currentIndex].timestampUs - frames.first().timestampUs,
            totalTimestampUs = frames.last().timestampUs - frames.first().timestampUs,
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
    val l10nPause = stringResource(Res.string.session_pause)
    val l10nPlay = stringResource(Res.string.session_play)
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
                            isPlaying -> com.lumina.ui.components.home.OmarchyHomeIcons.Pause
                            currentIndex >= lastIndex -> com.lumina.ui.components.home.OmarchyHomeIcons.Replay
                            else -> com.lumina.ui.components.home.OmarchyHomeIcons.Play
                        }
                    Icon(
                        imageVector = icon,
                        contentDescription = if (isPlaying) l10nPause else l10nPlay,
                        tint = MaterialTheme.colorScheme.onPrimary,
                    )
                }
            }
            // Speed selector.
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                PLAYBACK_SPEEDS.forEach { value ->
                    LuminaChip(selected = speed == value, onClick = { onSpeedChanged(value) }, label = speedLabel(value))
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
/** A quiet link below the computer list; recordings are secondary to connecting. */
@Composable
fun RecordingsHomeEntry(recordings: List<SessionRecording>, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val count = recordings.size
    com.lumina.ui.components.OmarchyTextButton(onClick = onOpen, modifier = modifier.heightIn(min = 44.dp)) {
        Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Record, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(
            text = pluralStringResource(Res.plurals.sui_recordings_count, count, count),
            style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, letterSpacing = 0.sp),
        )
    }
}

@Composable
private fun LoadingState() {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = stringResource(Res.string.ui_loading_recording_3d4d87),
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
    val l10nPlay = stringResource(Res.string.session_play)
    if (!visible) return
    LuminaToolSheet(title = stringResource(Res.string.ui_recordings_38adb0), onDismiss = onDismiss, maxPanelWidth = 480.dp) {
        if (recordings.isEmpty()) {
            LuminaDialogText(stringResource(Res.string.ui_no_saved_recordings_yet_record_a_session_to_see__661c27))
        } else {
            LuminaChoiceGroup {
                recordings.forEachIndexed { index, recording ->
                    if (index > 0) LuminaChoiceDivider()
                    LuminaChoiceRow(
                        title = recording.name,
                        onClick = { onPlay(recording) },
                        icon = com.lumina.ui.components.home.OmarchyHomeIcons.Record,
                        trailing = {
                            Icon(
                                com.lumina.ui.components.home.OmarchyHomeIcons.Play,
                                l10nPlay,
                                Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        },
                    )
                }
            }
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
