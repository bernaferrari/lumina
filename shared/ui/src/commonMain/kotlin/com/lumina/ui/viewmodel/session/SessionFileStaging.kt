package com.lumina.ui.viewmodel.session

import com.lumina.engine.protocol.FileTransferHandle
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.ui.platform.StagedTransferLease
import com.lumina.ui.platform.claimStagedTransfer
import com.lumina.ui.platform.discardUnclaimedStagedTransfer
import com.lumina.ui.platform.releaseStagedTransfer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Binds minted staging capabilities before native admission, including early completion and retirement. */
internal class SessionFileStaging(private val release: suspend (StagedTransferLease) -> Boolean = ::releaseStagedTransfer) {
    private class Upload(val lease: StagedTransferLease, var id: String? = null)
    private class Owner(val engine: ProtocolEngine) {
        var retired = false
        val terminals = mutableSetOf<String>()
        val uploads = mutableListOf<Upload>()
        var admitting = 0
    }
    private val lock = Mutex()
    private val owners = mutableListOf<Owner>()

    private fun owner(engine: ProtocolEngine): Owner = owners.firstOrNull { it.engine === engine }
        ?: Owner(engine).also { owners.add(it) }

    suspend fun send(
        engine: ProtocolEngine,
        path: String,
        operation: suspend () -> Result<FileTransferHandle>,
    ): Result<FileTransferHandle> {
        val lease = try {
            claimStagedTransfer(path)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { discardUnclaimedStagedTransfer(path) }
            throw cancelled
        } catch (error: Exception) {
            return Result.failure(error)
        }
        val upload = lease?.let(::Upload)
        var admitted: Owner? = null
        try {
            val state = lock.withLock {
                owner(engine).also {
                    it.admitting++
                    if (upload != null) it.uploads.add(upload)
                }
            }
            admitted = state
            if (lock.withLock { state.retired }) return Result.failure(IllegalStateException("Session is not connected"))
            val result = operation()
            (result.exceptionOrNull() as? CancellationException)?.let { throw it }
            val retired = lock.withLock {
                upload?.id = result.getOrNull()?.id
                state.retired
            }
            if (result.isFailure || retired || lock.withLock { upload?.id in state.terminals }) {
                if (upload != null) cleanup(state, listOf(upload))
            }
            if (retired) {
                result.getOrNull()?.let { engine.cancelFileTransfer(it.id) }
                return Result.failure(IllegalStateException("Connection interrupted. Reconnect to send the file."))
            }
            return result
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                if (upload != null) {
                    admitted?.let { cleanup(it, listOf(upload)) } ?: release(upload.lease)
                }
            }
            throw cancelled
        } catch (error: Exception) {
            if (upload != null) {
                admitted?.let { cleanup(it, listOf(upload)) } ?: release(upload.lease)
            }
            return Result.failure(error)
        } finally {
            withContext(NonCancellable) {
                admitted?.let { state ->
                    lock.withLock { state.admitting-- }
                    if (lock.withLock { state.retired } && upload != null) cleanup(state, listOf(upload))
                }
            }
        }
    }

    suspend fun onTransfers(engine: ProtocolEngine, snapshot: List<FileTransferProgress>) {
        val (state, finished) = lock.withLock {
            val state = owner(engine)
            snapshot.filter { it.state.isTerminal }.forEach { state.terminals.add(it.transferId) }
            while (state.terminals.size > 64) state.terminals.remove(state.terminals.first())
            state to state.uploads.filter { it.id in state.terminals || state.retired }
        }
        cleanup(state, finished)
    }

    suspend fun retire(engine: ProtocolEngine, retryPendingDeletes: Boolean = false) {
        val (state, uploads) = lock.withLock {
            val state = owner(engine)
            state.retired = true
            state to state.uploads.toList()
        }
        cleanup(state, uploads)
        if (retryPendingDeletes) {
            // Windows may still hold a source while its bounded native write unwinds.
            // Retain and retry only minted capabilities, after disconnect has been requested.
            for (waitMillis in listOf(10L, 40L, 100L, 250L, 500L, 1_000L, 2_000L, 2_000L)) {
                if (lock.withLock { state.uploads.isEmpty() }) break
                delay(waitMillis)
                cleanup(state, lock.withLock { state.uploads.toList() })
            }
        }
        lock.withLock {
            // Pending admissions/deletes retain their exact owner; idle tombstones are bounded.
            val idle = owners.filter { it.retired && it.admitting == 0 && it.uploads.isEmpty() }
            idle.dropLast(64).forEach { owners.remove(it) }
        }
    }

    private suspend fun cleanup(state: Owner, uploads: List<Upload>) = withContext(NonCancellable) {
        for (upload in uploads) {
            if (release(upload.lease)) lock.withLock { state.uploads.remove(upload) }
        }
    }
}
