package dev.kioba.anchor.benchmark

import dev.kioba.anchor.EmptyEffect
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.OperationsPerInvocation
import org.openjdk.jmh.annotations.Param
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.State

/**
 * Measures `emit {}` end to end: the events channel, the forwarder, each handler's `Inbox`, the
 * handler flow and its `.anchor {}` action (`safeExecute`), down to `reduce`, with [handlers]
 * `connect<Bump>` handlers fanning out the same events.
 *
 * The [EVENT_BATCH] events go through bounded channels: the 64-event channel `emit {}` sends into
 * and each handler's 65-event inbox. The emitting coroutine suspends whenever they are full, so this
 * measures throughput under back-pressure, not the cost of one uncontended `emit {}`.
 *
 * Every invocation also builds its runtime and runs `subscribe()`, so each figure includes about
 * 1/[EVENT_BATCH] of a startup in time and B/op. Read `emit` together with [StartupBenchmark]: a
 * startup regression shows up in both.
 *
 * Guards against added hops, per-event allocations in error routing (`recordHandledEscape`), and
 * cost that grows faster than linearly in the number of handlers.
 */
@State(Scope.Thread)
public open class EventBenchmark {
  /** How many `connect<Bump>` handlers receive every event. */
  @Param("1", "4")
  public var handlers: Int = 1

  /** Starts subscriptions, emits [EVENT_BATCH] events and waits until every handler has reduced each one. */
  @Benchmark
  @OperationsPerInvocation(EVENT_BATCH)
  public fun emit(): Int =
    runBlocking {
      val fanOut = handlers
      val runtime =
        BenchRuntime(
          initialState = { BenchState() },
          effectScope = { EmptyEffect },
          subscriptions = {
            repeat(fanOut) {
              connect<Bump> { events -> events.anchor { reduce { copy(count = count + 1) } } }
            }
          },
        )
      val subscriber = launch(start = CoroutineStart.UNDISPATCHED) { runtime.subscribe() }
      repeat(EVENT_BATCH) { runtime.emit { Bump } }
      val done = runtime.viewState.first { it.count >= EVENT_BATCH * fanOut }.count
      subscriber.cancelAndJoin()
      done
    }
}
