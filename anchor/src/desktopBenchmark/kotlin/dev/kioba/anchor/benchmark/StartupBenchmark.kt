package dev.kioba.anchor.benchmark

import dev.kioba.anchor.Created
import dev.kioba.anchor.EmptyEffect
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.State

/**
 * Measures one full start of an anchor on the benchmark thread: construction, `init`, `subscribe()`
 * with two handlers until the first has seen `Created`, then teardown. It mirrors
 * `ContainerViewModel.init` without the ViewModel.
 *
 * Guards against growth in the per-screen startup cost, which is allocation-heavy.
 */
@State(Scope.Thread)
public open class StartupBenchmark {
  /** Starts and tears down one anchor; returns the count `init` set. */
  @Benchmark
  public fun startup(): Int =
    runBlocking {
      val runtime =
        BenchRuntime(
          initialState = { BenchState() },
          effectScope = { EmptyEffect },
          init = { reduce { copy(count = 1) } },
          subscriptions = {
            connect<Created> { events -> events.anchor { reduce { copy(ready = ready + 1) } } }
            connect<Bump> { events -> events.anchor { reduce { copy(count = count + 1) } } }
          },
        )
      runtime.consumeInitial()
      val subscriber = launch(start = CoroutineStart.UNDISPATCHED) { runtime.subscribe() }
      val state = runtime.viewState.first { it.ready >= 1 }
      subscriber.cancelAndJoin()
      state.count
    }
}
