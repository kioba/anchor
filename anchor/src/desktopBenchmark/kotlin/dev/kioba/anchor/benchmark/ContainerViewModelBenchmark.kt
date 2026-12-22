package dev.kioba.anchor.benchmark

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import dev.kioba.anchor.Created
import dev.kioba.anchor.EmptyEffect
import dev.kioba.anchor.viewmodel.ContainerViewModel
import dev.kioba.anchor.viewmodel.anchorContainerViewModelFactory
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.Level
import org.openjdk.jmh.annotations.OperationsPerInvocation
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.annotations.TearDown

/**
 * Measures the public path a consumer takes: `anchorContainerViewModelFactory`, then
 * `ViewModelProvider.create`, then [ContainerViewModel] running on `Dispatchers.Default`, cleared
 * through `ViewModelStore.clear()`.
 *
 * Report-only: both entries cross threads, so their timing is too noisy to gate. They show
 * `execute` dispatch overhead and the cost of a real ViewModel startup and teardown.
 */
@State(Scope.Thread)
public open class ContainerViewModelBenchmark {
  private val store: ViewModelStore = ViewModelStore()
  private val viewModel: ContainerViewModel<EmptyEffect, BenchState, Nothing> = provideViewModel(store)
  private var expected: Int = 0

  /** Clears the ViewModel shared by every [executeRoundTrip] invocation of the trial. */
  @TearDown(Level.Trial)
  public fun tearDown() {
    store.clear()
  }

  /** Executes [VM_BATCH] reducing actions and waits until the state shows all of them. */
  @Benchmark
  @OperationsPerInvocation(VM_BATCH)
  public fun executeRoundTrip(): Int =
    runBlocking {
      expected += VM_BATCH
      repeat(VM_BATCH) { viewModel.execute { reduce { copy(count = count + 1) } } }
      viewModel.viewState.first { it.count >= expected }.count
    }

  /** Creates a ViewModel, waits until its handler has seen `Created`, then clears it. */
  @Benchmark
  public fun startupAndClear(): Int =
    runBlocking {
      val scratch = ViewModelStore()
      val ready = provideViewModel(scratch).viewState.first { it.ready >= 1 }.ready
      scratch.clear()
      ready
    }
}

/** Builds a [ContainerViewModel] the way `RememberAnchor` does, through the public factory. */
private fun provideViewModel(
  store: ViewModelStore,
): ContainerViewModel<EmptyEffect, BenchState, Nothing> {
  val factory =
    anchorContainerViewModelFactory<EmptyEffect, BenchState> {
      create<EmptyEffect, BenchState, Nothing>(
        effectScope = { EmptyEffect },
        initialState = { BenchState() },
        subscriptions = {
          connect<Created> { events -> events.anchor { reduce { copy(ready = ready + 1) } } }
        },
      )
    }
  val owner =
    object : ViewModelStoreOwner {
      override val viewModelStore: ViewModelStore = store
    }
  @Suppress("UNCHECKED_CAST")
  return ViewModelProvider.create(owner, factory)[ContainerViewModel::class] as
    ContainerViewModel<EmptyEffect, BenchState, Nothing>
}
