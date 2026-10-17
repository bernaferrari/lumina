package com.lumina.ui.viewmodel.session

import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * A read-only projection of [source] that is itself a [StateFlow]: [value] is
 * always read through from the source (no extra coroutine, no lag behind the
 * Orbit container), and collectors only see distinct projected values. Slices
 * are data classes kept by reference when a reduce leaves them untouched, so
 * the distinct check is an identity hit for every unrelated change.
 */
@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
internal class DerivedStateFlow<S, T>(private val source: StateFlow<S>, private val project: (S) -> T) : StateFlow<T> {
    override val value: T get() = project(source.value)

    override val replayCache: List<T> get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<T>): Nothing {
        source.map(project).distinctUntilChanged().collect(collector)
        error("A StateFlow source never completes")
    }
}

/** Projects one slice of a [StateFlow]; see [DerivedStateFlow]. */
internal fun <S, T> StateFlow<S>.slice(project: (S) -> T): StateFlow<T> = DerivedStateFlow(this, project)
