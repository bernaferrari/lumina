package com.lumina.ui.platform

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A pending request owns work; attaching/detaching a UI never owns its lifetime.
 * launch() is serialized by the request's main-thread owner, once per Save.
 */
internal class ReceivedDocumentSaveOwner(dispatcher: CoroutineDispatcher = Dispatchers.Main) {
    private val supervisor = SupervisorJob()
    private val scope = CoroutineScope(supervisor + dispatcher)
    private var work: Job? = null
    private val _progress = MutableStateFlow(0f)
    val progress: StateFlow<Float> = _progress.asStateFlow()

    fun launch(block: suspend () -> Unit): Job {
        check(supervisor.isActive && work == null) { "Save work has already started or closed." }
        val launched = scope.launch(start = CoroutineStart.LAZY) { block() }
        work = launched
        launched.start()
        return launched
    }

    fun recordProgress(copied: Long, size: Long) {
        require(size >= 0 && copied in 0..size)
        _progress.value = if (size == 0L) 1f else (copied.toDouble() / size).toFloat()
    }

    /** Explicit user/request cancellation still waits for actual writer/resource retirement. */
    suspend fun cancelAndJoin() = withContext(NonCancellable) { supervisor.cancelAndJoin() }

    /** A result finisher joins from outside work, then retires its empty supervisor. */
    suspend fun joinAndRetire() = withContext(NonCancellable) {
        supervisor.complete()
        supervisor.join()
    }
}
