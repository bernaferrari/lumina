package com.lumina.domain.connectivity

/** Retry policy established by the network boundary, independent of display text. */
interface ConnectionRetryHint {
    val retryable: Boolean
}
