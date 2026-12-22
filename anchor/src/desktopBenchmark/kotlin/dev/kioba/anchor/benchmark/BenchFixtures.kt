package dev.kioba.anchor.benchmark

import dev.kioba.anchor.EmptyEffect
import dev.kioba.anchor.Event
import dev.kioba.anchor.Signal
import dev.kioba.anchor.ViewState
import dev.kioba.anchor.internal.AnchorRuntime

/** Operations per JMH invocation for the batched single-threaded benchmarks. */
internal const val BATCH: Int = 256

/** Events per JMH invocation for [EventBenchmark]; larger, so per-invocation start-up stays a few percent. */
internal const val EVENT_BATCH: Int = 512

/** Actions per JMH invocation for the ViewModel round trip. */
internal const val VM_BATCH: Int = 64

/** State of every benchmark anchor: a counter reducers increment, and how many handlers have seen `Created`. */
internal data class BenchState(
  val count: Int = 0,
  val ready: Int = 0,
) : ViewState

/** The signal benchmarks post. */
internal data object Ping : Signal

/** The event benchmarks emit. */
internal data object Bump : Event

/** The runtime the single-threaded benchmarks drive directly, through internal API, on the benchmark thread. */
internal typealias BenchRuntime = AnchorRuntime<EmptyEffect, BenchState, Nothing>

/** A runtime with no init and no subscriptions. */
internal fun plainRuntime(): BenchRuntime =
  BenchRuntime(
    initialState = { BenchState() },
    effectScope = { EmptyEffect },
  )
