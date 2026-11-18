package com.lumina.engine.host

import com.lumina.engine.quality.QualityLock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Serializes a host service's capture startup and teardown without ever
 * blocking the caller's (main) thread.
 *
 * Startup may hold the session lock across blocking native work (projection,
 * encoder and host socket start). Waiting for that lock on the main thread in
 * `Service.onDestroy` caused an ANR. [destroy] instead cancels startup first,
 * so a queued start never begins, then runs teardown on [teardownScope] — a
 * process-lifetime scope that survives the service's own scope — as soon as
 * any in-flight start releases the lock. Teardown therefore always runs, and
 * always after the start it races, so captured resources such as a
 * MediaProjection are released exactly when nothing else uses them.
 */
internal class HostSessionLifecycle(
    private val workScope: CoroutineScope,
    private val teardownScope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val sessionLock: Mutex = Mutex(),
) {
    private val stateLock = QualityLock()
    private var startup: Job? = null
    private var destroyed = false

    /** Start a session under the lock. Returns null once [destroy] has run. */
    fun launchStart(start: suspend () -> Unit): Job? = stateLock.withLock {
        if (destroyed) return@withLock null
        workScope.launch(dispatcher) {
            sessionLock.withLock {
                // A destroy that won the race while this start was queued wins.
                currentCoroutineContext().ensureActive()
                start()
            }
        }.also { startup = it }
    }

    /** Run [block] serialized with startup and teardown. Call off the main thread. */
    suspend fun <T> serialized(block: () -> T): T = sessionLock.withLock { block() }

    /**
     * Non-blocking final teardown. Returns the teardown job; callers on the main
     * thread must not wait for it.
     */
    fun destroy(teardown: () -> Unit): Job {
        val pending = stateLock.withLock {
            destroyed = true
            startup.also { startup = null }
        }
        pending?.cancel()
        return teardownScope.launch(dispatcher) {
            // Teardown must finish even if the teardown scope is later cancelled.
            withContext(NonCancellable) {
                sessionLock.withLock { teardown() }
            }
        }
    }
}
