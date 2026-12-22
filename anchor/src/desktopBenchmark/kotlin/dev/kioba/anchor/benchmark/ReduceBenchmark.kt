package dev.kioba.anchor.benchmark

import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.State

/**
 * Measures one `reduce {}` on [dev.kioba.anchor.internal.AnchorRuntime]: the reducer call plus the
 * `MutableStateFlow.update` compare-and-set.
 *
 * Guards against locking, history or wrapping added to every state update, and against an extra
 * allocation per reduce beyond the new state itself.
 */
@State(Scope.Thread)
public open class ReduceBenchmark {
  private val runtime: BenchRuntime = plainRuntime()

  /** One state update; returns the new count so the update cannot be eliminated. */
  @Benchmark
  public fun reduce(): Int {
    runtime.reduce { copy(count = count + 1) }
    return runtime.state.count
  }
}
