package com.lumina.engine.files

import com.lumina.engine.quality.QualityLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Authenticated native metadata only. Neither an ID nor a displayed name can open data. */
data class ReceivedCatalogFile(val token: String, val catalogId: String, val name: String, val size: Long)

data class ReceivedCatalogSnapshot(
    val revision: ULong,
    val files: List<ReceivedCatalogFile>,
    val pendingCount: Int,
    val retryableCount: Int,
)

data class ReceivedCatalogRecovery(
    val loading: Boolean = true,
    val files: List<ReceivedCatalogFile> = emptyList(),
    val pendingCount: Int = 0,
    val retryableCount: Int = 0,
    val error: String? = null,
)

/** One real native owner. Shutdown joins its actual worker before disposing its FFI handle. */
internal interface ReceivedCatalogSource {
    fun setCallback(callback: (ReceivedCatalogSnapshot) -> Unit)
    fun snapshot(): ReceivedCatalogSnapshot
    fun retryPending()
    fun shutdown()
}

/** App-local lifetime; callbacks never run UI work or call native code. */
internal class ReceivedCatalogStore(private val openPlatform: () -> ReceivedCatalogSource) {
    // IO lifetime serialization, separate from network/authority or native short memory gates.
    private val lifecycle = Mutex()
    private val memory = QualityLock()
    private var current: ReceivedCatalogSource? = null
    private var closed = false
    private var revision: ULong? = null
    private val mutableRecovery = MutableStateFlow(ReceivedCatalogRecovery())
    val recovery: StateFlow<ReceivedCatalogRecovery> = mutableRecovery.asStateFlow()

    suspend fun recover(): Result<Unit> = lifecycle.withLock {
        if (memory.withLock { closed }) return@withLock Result.failure(IllegalStateException("Received files are closed"))
        if (memory.withLock { current != null }) return@withLock Result.success(Unit)
        memory.withLock { mutableRecovery.value = mutableRecovery.value.copy(loading = true, error = null) }
        var acquired: ReceivedCatalogSource? = null
        try {
            val source = withContext(Dispatchers.IO) { openPlatform().also { acquired = it } }
            currentCoroutineContext().ensureActive()
            memory.withLock {
                check(!closed) { "Received files are closed" }
                current = source
                revision = null
            }
            withContext(Dispatchers.IO) {
                // Callback delivery updates a bounded memory snapshot only. No native reentry,
                // coroutine waits, UI callback or filesystem operation can run on the IO worker.
                source.setCallback { snapshot -> accept(source, snapshot) }
                accept(source, source.snapshot())
            }
            currentCoroutineContext().ensureActive()
            acquired = null
            Result.success(Unit)
        } catch (cancelled: CancellationException) {
            try {
                retireAcquired(acquired)
            } catch (cleanup: Exception) {
                cancelled.addSuppressed(cleanup)
            }
            throw cancelled
        } catch (failure: Exception) {
            try {
                retireAcquired(acquired)
            } catch (cleanup: Exception) {
                failure.addSuppressed(cleanup)
            }
            memory.withLock {
                if (!closed) {
                    mutableRecovery.value = mutableRecovery.value.copy(
                        loading = false,
                        error = "Couldn’t load the list of received files. The files themselves are safe in the received folder.",
                    )
                }
            }
            Result.failure(failure)
        }
    }

    private fun accept(source: ReceivedCatalogSource, snapshot: ReceivedCatalogSnapshot) = memory.withLock {
        if (closed || current !== source || revision?.let { snapshot.revision <= it } == true) return@withLock
        check(snapshot.files.size <= 64 && snapshot.pendingCount in 0..8 && snapshot.retryableCount in 0..snapshot.pendingCount)
        check(snapshot.files.all { it.token.isNotBlank() && it.catalogId.isNotBlank() && it.size >= 0 })
        check(snapshot.files.map { it.token }.toSet().size == snapshot.files.size)
        check(snapshot.files.map { it.catalogId }.toSet().size == snapshot.files.size)
        revision = snapshot.revision
        mutableRecovery.value = ReceivedCatalogRecovery(
            loading = false,
            files = snapshot.files.toList(),
            pendingCount = snapshot.pendingCount,
            retryableCount = snapshot.retryableCount,
        )
    }

    private suspend fun retireAcquired(source: ReceivedCatalogSource?) {
        memory.withLock {
            if (current === source) {
                current = null
                revision = null
            }
            if (!closed) {
                mutableRecovery.value = ReceivedCatalogRecovery(
                    loading = false,
                    error = "Restore was interrupted. Try again.",
                )
            }
        }
        if (source != null) withContext(NonCancellable + Dispatchers.IO) { source.shutdown() }
    }

    suspend fun retryPending(): Result<Unit> = lifecycle.withLock {
        val source = memory.withLock { if (closed) null else current }
            ?: return@withLock Result.failure(IllegalStateException("Received files need recovery"))
        try {
            withContext(Dispatchers.IO) { source.retryPending() }
            Result.success(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            memory.withLock {
                if (!closed && current === source) {
                    mutableRecovery.value = mutableRecovery.value.copy(
                        error = "Couldn't finish received downloads. Try again.",
                    )
                }
            }
            Result.failure(failure)
        }
    }

    /** Retire callback acceptance first; await real owned initialization and native shutdown. */
    suspend fun shutdown(): Result<Unit> = withContext(NonCancellable) {
        memory.withLock { closed = true }
        lifecycle.withLock {
            val source = memory.withLock {
                val owned = current
                current = null
                revision = null
                mutableRecovery.value = ReceivedCatalogRecovery(loading = false)
                owned
            }
            try {
                withContext(Dispatchers.IO) { source?.shutdown() }
                Result.success(Unit)
            } catch (failure: Exception) {
                Result.failure(failure)
            }
        }
    }
}

internal expect fun openPlatformReceivedCatalog(): ReceivedCatalogSource

internal expect val supportsDurableReceivedCatalog: Boolean
