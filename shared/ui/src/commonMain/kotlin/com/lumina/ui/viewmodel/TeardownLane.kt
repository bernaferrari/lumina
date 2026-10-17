package com.lumina.ui.viewmodel

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Work that must finish outside a session's cancelled tree. Every launch gets its
 * own [SupervisorJob] under the app scope that completes with that work, so a
 * closed session leaves no Job attached to the app scope (one long-lived lane Job
 * per session used to stay there forever).
 */
internal class TeardownLane(private val parent: Job?) {
    fun launch(block: suspend CoroutineScope.() -> Unit): Job {
        val owner = SupervisorJob(parent)
        return CoroutineScope(owner + Dispatchers.Default).launch(block = block).also { owner.complete() }
    }
}
