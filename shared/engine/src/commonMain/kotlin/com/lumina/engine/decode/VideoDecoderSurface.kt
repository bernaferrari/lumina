package com.lumina.engine.decode

import com.lumina.engine.quality.QualityLock

/** Presentation bindings are addressed by native owner and exact UI surface identity. */
object VideoDecoderSurface {
    private val registryLock = QualityLock()
    private val bindings = mutableMapOf<Long, Binding>()

    class Registration internal constructor(internal val generation: Long, private val binding: Binding) {
        fun close() {
            registryLock.withLock {
                if (bindings[generation] === binding) bindings.remove(generation)
            }
            binding.retire()
        }
    }

    internal class Binding(
        private val generation: Long,
        private val attachHandler: (Any, Int, Int) -> Unit,
        private val detachHandler: () -> Unit,
    ) {
        private val lock = QualityLock()
        private var retired = false
        private var surface: Any? = null
        private var width = 0
        private var height = 0

        private fun isCurrent(): Boolean = registryLock.withLock { bindings[generation] === this }

        fun attach(next: Any, nextWidth: Int, nextHeight: Int) = lock.withLock {
            if (retired || !isCurrent()) return@withLock
            val safeWidth = nextWidth.coerceAtLeast(1)
            val safeHeight = nextHeight.coerceAtLeast(1)
            if (surface === next && width == safeWidth && height == safeHeight) return@withLock
            if (surface !== next) detachCurrent()
            attachHandler(next, safeWidth, safeHeight)
            if (retired || !isCurrent()) {
                detachHandler()
                return@withLock
            }
            surface = next
            width = safeWidth
            height = safeHeight
        }

        fun detach(expectedSurface: Any) = lock.withLock {
            if (!retired && isCurrent() && surface === expectedSurface) detachCurrent()
        }

        fun retire() = lock.withLock {
            if (retired) return@withLock
            retired = true
            detachCurrent()
        }

        private fun detachCurrent() {
            if (surface == null) return
            surface = null
            width = 0
            height = 0
            detachHandler()
        }
    }

    fun register(
        nativeSessionGeneration: Long,
        attach: (surface: Any, width: Int, height: Int) -> Unit,
        detach: () -> Unit,
    ): Registration {
        require(nativeSessionGeneration > 0L) { "A live native viewer owner is required." }
        val binding = Binding(nativeSessionGeneration, attach, detach)
        val previous = registryLock.withLock {
            check(bindings.containsKey(nativeSessionGeneration) || bindings.size < 16) { "Too many presentation owners." }
            bindings.put(nativeSessionGeneration, binding)
        }
        // Platform callbacks can wait for a codec worker. Only this binding is serialized.
        previous?.retire()
        return Registration(nativeSessionGeneration, binding)
    }

    fun attach(nativeSessionGeneration: Long, surface: Any, width: Int, height: Int) {
        registryLock.withLock { bindings[nativeSessionGeneration] }?.attach(surface, width, height)
    }

    fun detach(nativeSessionGeneration: Long, surface: Any) {
        registryLock.withLock { bindings[nativeSessionGeneration] }?.detach(surface)
    }
}
