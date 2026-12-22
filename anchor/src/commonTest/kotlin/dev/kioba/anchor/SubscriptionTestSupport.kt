package dev.kioba.anchor

import dev.kioba.anchor.internal.AnchorRuntime
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** An anchor with only subscriptions and error handlers, for tests of `connect()` error routing. */
internal fun subscribedAnchor(
  onDomainError: (suspend ErrorScope<EmptyEffect, TestState>.(TestError) -> Unit)? = null,
  defect: (suspend ErrorScope<EmptyEffect, TestState>.(Throwable) -> Unit)? = null,
  subscriptions: suspend SubscriptionsScope<EmptyEffect, TestState, TestError>.() -> Unit,
): AnchorRuntime<EmptyEffect, TestState, TestError> =
  AnchorRuntime(
    initialState = { TestState(value = 0) },
    effectScope = { EmptyEffect },
    subscriptions = subscriptions,
    onDomainError = onDomainError,
    defect = defect,
  )

/**
 * Runs [block] while this anchor's subscriptions run, then tears them down, so
 * no listener outlives the test. Events emitted before the handlers start are
 * held by the event channel and delivered once they do.
 */
internal suspend fun AnchorRuntime<*, *, *>.whileSubscribed(
  block: suspend () -> Unit,
): Unit =
  coroutineScope {
    val subscriber = launch { subscribe() }
    try {
      block()
    } finally {
      subscriber.cancelAndJoin()
    }
  }

/** Waits up to two seconds until this list holds at least [size] items, and returns it. */
internal suspend fun <T> MutableStateFlow<List<T>>.awaitSize(
  size: Int,
): List<T> =
  withTimeout(2_000) { first { it.size >= size } }

/** Appends [name] to [ended] when this flow ends for any reason: completion, failure or cancellation. */
internal fun <T> Flow<T>.recordEnd(
  ended: MutableStateFlow<List<String>>,
  name: String,
): Flow<T> =
  onCompletion { ended.update { it + name } }
