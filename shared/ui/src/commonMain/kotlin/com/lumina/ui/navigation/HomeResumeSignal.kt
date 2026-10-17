package com.lumina.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue

/**
 * "Home is showing again because a session ended", delivered once.
 *
 * A counter alone replays: every fresh Home composition (back from Settings, or the
 * Home drawn behind a session that is still connecting) saw a non-zero count and reset
 * Home mid-connect. Each [raise] is consumed by exactly one [consume].
 */
@Stable
class HomeResumeSignal {
    private var raised by mutableIntStateOf(0)
    private var consumed = 0

    /** Observed by the consumer so a new return relaunches it. */
    val revision: Int get() = raised

    /** A session route left the back stack. */
    fun raise() {
        raised++
    }

    /** True once per [raise]; later and concurrent consumers get false. */
    fun consume(): Boolean {
        if (consumed == raised) return false
        consumed = raised
        return true
    }
}

/** Runs [onResume] once per return from a session, never on a mere (re)composition. */
@Composable
internal fun ConsumeHomeResume(signal: HomeResumeSignal?, onResume: () -> Unit) {
    if (signal == null) return
    val current by rememberUpdatedState(onResume)
    val revision = signal.revision
    LaunchedEffect(signal, revision) {
        if (signal.consume()) current()
    }
}
