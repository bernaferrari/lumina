package com.lumina.engine.protocol

import com.lumina.engine.quality.QualityLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * Connection state of one native protocol engine.
 *
 * The connect path, native pump callbacks, the connection-loss monitor and UI
 * callers all touch this state from different dispatchers and threads. One lock
 * guards every field, so readers never see a stale or half-published
 * connection. Per-connection resources (control lease and background scope)
 * leave the state exactly once through [Released], which the caller releases
 * outside the lock; a racing retirement and disconnect cannot both close them,
 * and a late retirement can never close a newer connection's lease.
 */
internal class NativeConnectionState<Lease : Any, Assets : Any>(private val closeLease: (Lease) -> Unit) {
    private val lock = QualityLock()
    private var connected = false
    private var endpoint: String? = null
    private var nativeOpen = false
    private var lease: Lease? = null
    private var assets: Assets? = null
    private var scope: CoroutineScope? = null

    val isConnected: Boolean get() = lock.withLock { connected }
    val connectedEndpoint: String? get() = lock.withLock { endpoint }
    val nativeSessionOpen: Boolean get() = lock.withLock { nativeOpen }
    val controlLease: Lease? get() = lock.withLock { lease }
    val companionAssets: Assets? get() = lock.withLock { assets }

    /** Resources taken out of the state; [release] closes them at most once. */
    inner class Released internal constructor(private var lease: Lease?, private var scope: CoroutineScope?) {
        fun release() {
            val (takenLease, takenScope) = lock.withLock {
                (lease to scope).also {
                    lease = null
                    scope = null
                }
            }
            takenLease?.let(closeLease)
            takenScope?.cancel()
        }
    }

    /** Hide the previous connection before a new attempt starts. */
    fun clearConnected() = lock.withLock {
        connected = false
        endpoint = null
    }

    /** Install a new attempt's resources; returns the previous attempt's to release. */
    fun begin(lease: Lease, assets: Assets, scope: CoroutineScope): Released = lock.withLock {
        val previous = Released(this.lease, this.scope)
        connected = false
        endpoint = null
        this.lease = lease
        this.assets = assets
        this.scope = scope
        previous
    }

    fun markNativeOpen() = lock.withLock { nativeOpen = true }

    /** Publish a fully registered connection. */
    fun publishConnected(endpoint: String?) = lock.withLock {
        connected = true
        this.endpoint = endpoint
    }

    /**
     * The transport was lost. Observable state clears immediately; the native
     * session stays open until [beginDisconnect] tears it down.
     */
    fun retire(): Released = lock.withLock {
        connected = false
        endpoint = null
        assets = null
        Released(lease, scope).also {
            lease = null
            scope = null
        }
    }

    /**
     * Start an explicit disconnect. Always hands out the remaining resources;
     * [Teardown.nativeTeardown] is false when nothing native is open, so
     * repeated disconnects stay idempotent.
     */
    fun beginDisconnect(): Teardown = lock.withLock {
        val needsTeardown = connected || nativeOpen
        connected = false
        endpoint = null
        assets = null
        Teardown(Released(lease, scope), needsTeardown).also {
            lease = null
            scope = null
        }
    }

    fun finishDisconnect() = lock.withLock { nativeOpen = false }

    inner class Teardown internal constructor(val released: Released, val nativeTeardown: Boolean)
}

/**
 * The background scope of the current connection attempt. [renew] cancels the
 * previous attempt's work; [cancel] runs on disconnect. Work launched for a
 * connection therefore never outlives it.
 */
internal class OwnedConnectionScope {
    private val lock = QualityLock()
    private var current: CoroutineScope? = null

    fun renew(): CoroutineScope {
        val fresh = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        lock.withLock { current.also { current = fresh } }?.cancel()
        return fresh
    }

    fun cancel() {
        lock.withLock { current.also { current = null } }?.cancel()
    }
}
