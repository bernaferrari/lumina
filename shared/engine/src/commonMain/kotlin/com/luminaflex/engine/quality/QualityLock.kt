package com.luminaflex.engine.quality

/** Reentrant lock for the synchronous quality-controller API. */
internal expect class QualityLock() { fun <T> withLock(block: () -> T): T }
