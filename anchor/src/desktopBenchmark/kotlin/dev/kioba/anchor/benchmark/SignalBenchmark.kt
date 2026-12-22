package dev.kioba.anchor.benchmark

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.OperationsPerInvocation
import org.openjdk.jmh.annotations.Param
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.State

/**
 * Measures `post {}` through `SignalBus.post`: the lock, the live-or-hold decision and the emit, in
 * three [mode]s.
 *
 * - `live`: an accept-all collector on `signals` receives every signal.
 * - `typed`: a `signalsMatching` collector, the path `HandleSignal` takes, receives every signal.
 * - `held`: no collector, so every post takes the hold-until-accepted path at capacity, dropping the
 *   oldest held signal.
 *
 * Guards against lock contention or extra copies on the signal path, per-acceptor or per-signal
 * overhead on the typed path, and unbounded or quadratic work in the hold queue.
 */
@State(Scope.Thread)
public open class SignalBenchmark {
  /** Which collector, if any, is attached while posting. */
  @Param("live", "typed", "held")
  public var mode: String = "live"

  private val runtime: BenchRuntime = plainRuntime()

  /** Posts [BATCH] signals and, with a collector, waits until it has received them all. */
  @Benchmark
  @OperationsPerInvocation(BATCH)
  public fun post(): Int =
    runBlocking {
      var received = 0
      val collector =
        when (mode) {
          "live" -> launch(start = CoroutineStart.UNDISPATCHED) { runtime.signals.collect { received++ } }
          "typed" ->
            launch(start = CoroutineStart.UNDISPATCHED) {
              runtime.signalsMatching { it is Ping }.collect { received++ }
            }
          else -> null
        }
      repeat(BATCH) { runtime.post { Ping } }
      if (collector != null) {
        while (received < BATCH) yield()
        collector.cancelAndJoin()
      }
      received + runtime.state.count
    }
}
