package dev.kioba.anchor

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import dev.kioba.anchor.internal.AnchorRuntime
import dev.kioba.anchor.internal.safeExecute
import dev.kioba.anchor.viewmodel.ContainerViewModel
import dev.kioba.anchor.viewmodel.ContainerViewModelFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals

private sealed interface SilentEvent : Event {
  data class Load(val fail: Boolean) : SilentEvent

  data object Ping : SilentEvent
}

private class SilentFailure(message: String) : RuntimeException(message)

private class WrappedFailure(message: String, cause: Throwable) : RuntimeException(message, cause)

/**
 * Errors that used to end work without reaching any handler, or reach it more
 * than once: a cancellation that does not come from cancelling the coroutine
 * (a `withTimeout` expiry, a `Deferred` cancelled elsewhere), a `raise` with no
 * `onDomainError`, and a `defect` handler that throws inside a subscription,
 * which used to be invoked again with its own exception. Each is checked on
 * the path it breaks: an `.anchor {}` listener, an executed action, or `init`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SilentEndingTest {

  private fun createAnchor(
    init: (suspend Anchor<EmptyEffect, TestState, TestError>.() -> Unit)? = null,
    defect: (suspend ErrorScope<EmptyEffect, TestState>.(Throwable) -> Unit)? = null,
    subscriptions: (suspend SubscriptionsScope<EmptyEffect, TestState, TestError>.() -> Unit)? = null,
  ): AnchorRuntime<EmptyEffect, TestState, TestError> =
    AnchorRuntime(
      initialState = { TestState(value = 0) },
      effectScope = { EmptyEffect },
      init = init,
      subscriptions = subscriptions,
      defect = defect,
    )

  /**
   * Starts the anchor in a [ContainerViewModel], runs [block] with it, and
   * clears the ViewModel afterwards so no subscription outlives the test.
   */
  private suspend fun AnchorRuntime<EmptyEffect, TestState, TestError>.inViewModel(
    block: suspend (ContainerViewModel<EmptyEffect, TestState, TestError>) -> Unit,
  ) {
    val store = ViewModelStore()
    val owner =
      object : ViewModelStoreOwner {
        override val viewModelStore: ViewModelStore = store
      }
    val runtime = this
    val provider = ViewModelProvider.create(owner, ContainerViewModelFactory { ContainerViewModel(runtime) })

    @Suppress("UNCHECKED_CAST")
    val viewModel = provider[ContainerViewModel::class] as ContainerViewModel<EmptyEffect, TestState, TestError>
    try {
      block(viewModel)
    } finally {
      store.clear()
    }
  }

  /**
   * Runs [block] behind `safeExecute` the way `ContainerViewModel.execute`
   * does, in a scope whose exception handler records what escapes instead of
   * handing it to the platform (which aborts Kotlin/Native). Returns the
   * finished job and the escaped exception, if any.
   */
  private suspend fun AnchorRuntime<EmptyEffect, TestState, TestError>.executeMirror(
    block: suspend Anchor<EmptyEffect, TestState, TestError>.() -> Unit,
  ): Pair<Job, Throwable?> {
    val escaped = CompletableDeferred<Throwable>()
    val scope =
      CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> escaped.complete(e) },
      )
    try {
      val runtime = this
      val job = scope.launch { safeExecute(runtime, runtime.onDomainError, runtime.defect) { runtime.block() } }
      job.join()
      return job to (if (escaped.isCompleted) escaped.await() else null)
    } finally {
      scope.cancel()
    }
  }

  /**
   * An anchor whose single `Ping` handler sets the state to 1, so a test can
   * tell whether subscriptions run after `init`.
   */
  private fun pingAnchor(
    init: suspend Anchor<EmptyEffect, TestState, TestError>.() -> Unit,
    defect: suspend ErrorScope<EmptyEffect, TestState>.(Throwable) -> Unit,
  ): AnchorRuntime<EmptyEffect, TestState, TestError> =
    createAnchor(
      init = init,
      defect = defect,
      subscriptions = {
        connect<SilentEvent.Ping> { events -> events.anchor { reduce { copy(value = 1) } } }
      },
    )

  /** Emits `Ping` and returns the state value once a subscription handled it, or after a second. */
  private suspend fun AnchorRuntime<EmptyEffect, TestState, TestError>.pingHandled(): Int {
    emit { SilentEvent.Ping }
    withTimeoutOrNull(1_000) { viewState.first { it.value == 1 } }
    return viewState.value.value
  }

  /** A `defect` handler that records each message and then throws. */
  private fun throwingDefect(
    defects: MutableStateFlow<List<String?>>,
  ): suspend ErrorScope<EmptyEffect, TestState>.(Throwable) -> Unit =
    { e ->
      defects.update { it + e.message }
      throw IllegalStateException("defect handler failed")
    }

  @Test
  fun `a timeout inside an anchor action reaches defect and the listener survives`(): Unit =
    runBlocking {
      val loads = MutableStateFlow<List<Boolean>>(emptyList())
      val defects = MutableStateFlow<List<Throwable>>(emptyList())
      val ended = MutableStateFlow<List<String>>(emptyList())
      val anchor =
        subscribedAnchor(defect = { e -> defects.update { it + e } }) {
          connect<SilentEvent.Load> { events ->
            events
              .anchor { event ->
                if (event.fail) withTimeout(1) { awaitCancellation() }
                loads.update { it + event.fail }
              }.recordEnd(ended, "load")
          }
        }

      anchor.whileSubscribed {
        anchor.emit { SilentEvent.Load(fail = true) }
        anchor.emit { SilentEvent.Load(fail = false) }
        withTimeoutOrNull(1_000) { loads.first { it.isNotEmpty() } }

        assertEquals(
          Triple(listOf(false), listOf<String?>("TimeoutCancellationException"), emptyList()),
          Triple(loads.value, defects.value.map { it::class.simpleName }, ended.value),
        )
      }
    }

  @Test
  fun `awaiting a Deferred cancelled elsewhere inside an anchor action reaches defect`(): Unit =
    runBlocking {
      val cancelledElsewhere = CompletableDeferred<Unit>().apply { cancel() }
      val loads = MutableStateFlow<List<Boolean>>(emptyList())
      val defects = MutableStateFlow<List<Throwable>>(emptyList())
      val ended = MutableStateFlow<List<String>>(emptyList())
      val anchor =
        subscribedAnchor(defect = { e -> defects.update { it + e } }) {
          connect<SilentEvent.Load> { events ->
            events
              .anchor { event ->
                if (event.fail) cancelledElsewhere.await()
                loads.update { it + event.fail }
              }.recordEnd(ended, "load")
          }
        }

      anchor.whileSubscribed {
        anchor.emit { SilentEvent.Load(fail = true) }
        anchor.emit { SilentEvent.Load(fail = false) }
        withTimeoutOrNull(1_000) { loads.first { it.isNotEmpty() } }

        assertEquals(
          Triple(listOf(false), 1, emptyList()),
          Triple(loads.value, defects.value.size, ended.value),
        )
      }
    }

  /** The next event would cancel the timing-out inner flow, so the test waits for `defect` before sending it. */
  @Test
  fun `a timeout inside an inner flow ending in anchorErrors reaches defect and the listener survives`(): Unit =
    runBlocking {
      val loads = MutableStateFlow<List<Boolean>>(emptyList())
      val defects = MutableStateFlow<List<Throwable>>(emptyList())
      val ended = MutableStateFlow<List<String>>(emptyList())
      val anchor =
        subscribedAnchor(defect = { e -> defects.update { it + e } }) {
          connect<SilentEvent.Load> { events ->
            events
              .flatMapLatest { event ->
                flow {
                  if (event.fail) withTimeout(1) { awaitCancellation() }
                  emit(event.fail)
                }.anchorErrors()
              }.anchor { fail -> loads.update { it + fail } }
              .recordEnd(ended, "load")
          }
        }

      anchor.whileSubscribed {
        anchor.emit { SilentEvent.Load(fail = true) }
        withTimeoutOrNull(1_000) { defects.first { it.isNotEmpty() } }
        anchor.emit { SilentEvent.Load(fail = false) }
        withTimeoutOrNull(1_000) { loads.first { it.isNotEmpty() } }

        assertEquals(
          Triple(listOf(false), listOf<String?>("TimeoutCancellationException"), emptyList()),
          Triple(loads.value, defects.value.map { it::class.simpleName }, ended.value),
        )
      }
    }

  @Test
  fun `a timeout inside an executed action reaches defect`(): Unit =
    runBlocking {
      val defects = MutableStateFlow<List<Throwable>>(emptyList())
      val anchor = createAnchor(defect = { e -> defects.update { it + e } })

      anchor.inViewModel { viewModel ->
        viewModel.execute { withTimeout(1) { awaitCancellation() } }
        withTimeoutOrNull(1_000) { defects.first { it.isNotEmpty() } }

        assertEquals(listOf<String?>("TimeoutCancellationException"), defects.value.map { it::class.simpleName })
      }
    }

  @Test
  fun `a timeout in init reaches defect and subscriptions still run`(): Unit =
    runBlocking {
      val initJob = CompletableDeferred<Job>()
      val defects = MutableStateFlow<List<Throwable>>(emptyList())
      val anchor =
        pingAnchor(
          init = {
            initJob.complete(currentCoroutineContext().job)
            withTimeout(1) { awaitCancellation() }
          },
          defect = { e -> defects.update { it + e } },
        )

      anchor.inViewModel {
        withTimeoutOrNull(1_000) { initJob.await().join() }

        assertEquals(
          Pair(listOf<String?>("TimeoutCancellationException"), 1),
          Pair(defects.value.map { it::class.simpleName }, anchor.pingHandled()),
        )
      }
    }

  @Test
  fun `clearing the ViewModel while an action is suspended does not reach defect`(): Unit =
    runBlocking {
      val action = CompletableDeferred<Job>()
      val defects = MutableStateFlow<List<Throwable>>(emptyList())
      val anchor = createAnchor(defect = { e -> defects.update { it + e } })

      anchor.inViewModel { viewModel ->
        viewModel.execute {
          action.complete(currentCoroutineContext().job)
          awaitCancellation()
        }
        withTimeout(2_000) { action.await() }
      }
      val job = action.await()
      withTimeout(2_000) { job.join() }

      assertEquals(Pair(true, emptyList()), Pair(job.isCancelled, defects.value))
    }

  @Test
  fun `a domain error with only defect configured reaches defect as DomainDefectException and the listener survives`(): Unit =
    runBlocking {
      val loads = MutableStateFlow<List<Boolean>>(emptyList())
      val defects = MutableStateFlow<List<Throwable>>(emptyList())
      val ended = MutableStateFlow<List<String>>(emptyList())
      val anchor =
        subscribedAnchor(defect = { e -> defects.update { it + e } }) {
          connect<SilentEvent.Load> { events ->
            events
              .anchor { event ->
                if (event.fail) raise(TestError.NotFound)
                loads.update { it + event.fail }
              }.recordEnd(ended, "load")
          }
        }

      anchor.whileSubscribed {
        anchor.emit { SilentEvent.Load(fail = true) }
        anchor.emit { SilentEvent.Load(fail = false) }
        withTimeoutOrNull(1_000) { loads.first { it.isNotEmpty() } }

        assertEquals(
          Triple(listOf(false), listOf<Any?>(TestError.NotFound), emptyList()),
          Triple(loads.value, defects.value.map { (it as? DomainDefectException)?.error }, ended.value),
        )
      }
    }

  @Test
  fun `a domain error in an executed action with only defect configured reaches defect`(): Unit =
    runBlocking {
      val defects = MutableStateFlow<List<Throwable>>(emptyList())
      val anchor = createAnchor(defect = { e -> defects.update { it + e } })

      anchor.inViewModel { viewModel ->
        viewModel.execute {
          @Suppress("UNCHECKED_CAST")
          (this as Anchor<EmptyEffect, TestState, TestError>).raise(TestError.NotFound)
        }
        withTimeoutOrNull(1_000) { defects.first { it.isNotEmpty() } }

        assertEquals(listOf<Any?>(TestError.NotFound), defects.value.map { (it as? DomainDefectException)?.error })
      }
    }

  @Test
  fun `a domain error in init with only defect configured reaches defect and subscriptions still run`(): Unit =
    runBlocking {
      val initJob = CompletableDeferred<Job>()
      val defects = MutableStateFlow<List<Throwable>>(emptyList())
      val anchor =
        pingAnchor(
          init = {
            initJob.complete(currentCoroutineContext().job)
            raise(TestError.NotFound)
          },
          defect = { e -> defects.update { it + e } },
        )

      anchor.inViewModel {
        withTimeoutOrNull(1_000) { initJob.await().join() }

        assertEquals(
          Pair(listOf<Any?>(TestError.NotFound), 1),
          Pair(defects.value.map { (it as? DomainDefectException)?.error }, anchor.pingHandled()),
        )
      }
    }

  @Test
  fun `a domain error with no handlers still stops the action silently`(): Unit =
    runBlocking {
      val anchor = createAnchor()

      val (job, escaped) = anchor.executeMirror { raise(TestError.NotFound) }

      assertEquals(Pair(true, null), Pair(job.isCancelled, escaped))
    }

  @Test
  fun `a timeout with no defect still stops the action silently`(): Unit =
    runBlocking {
      val anchor = createAnchor()

      val (job, escaped) = anchor.executeMirror { withTimeout(1) { awaitCancellation() } }

      assertEquals(Pair(true, null), Pair(job.isCancelled, escaped))
    }

  @Test
  fun `a defect handler that throws inside an anchor action is invoked once`(): Unit =
    runBlocking {
      val defects = MutableStateFlow<List<String?>>(emptyList())
      val ended = MutableStateFlow<List<String>>(emptyList())
      val anchor =
        subscribedAnchor(defect = throwingDefect(defects)) {
          connect<SilentEvent.Load> { events ->
            events.anchor { throw SilentFailure("action failed") }.recordEnd(ended, "load")
          }
        }

      anchor.whileSubscribed {
        anchor.emit { SilentEvent.Load(fail = true) }
        ended.awaitSize(1)

        assertEquals(listOf<String?>("action failed"), defects.value)
      }
    }

  @Test
  fun `a defect handler that throws inside an anchor action of a flatMapLatest inner flow is invoked once`(): Unit =
    runBlocking {
      val defects = MutableStateFlow<List<String?>>(emptyList())
      val ended = MutableStateFlow<List<String>>(emptyList())
      val anchor =
        subscribedAnchor(defect = throwingDefect(defects)) {
          connect<SilentEvent.Load> { events ->
            events
              .flatMapLatest { event ->
                flowOf(event).anchor { throw SilentFailure("action failed") }
              }.recordEnd(ended, "load")
          }
        }

      anchor.whileSubscribed {
        anchor.emit { SilentEvent.Load(fail = true) }
        ended.awaitSize(1)

        assertEquals(listOf<String?>("action failed"), defects.value)
      }
    }

  @Test
  fun `a defect handler that throws inside anchorErrors is invoked once`(): Unit =
    runBlocking {
      val defects = MutableStateFlow<List<String?>>(emptyList())
      val ended = MutableStateFlow<List<String>>(emptyList())
      val anchor =
        subscribedAnchor(defect = throwingDefect(defects)) {
          connect<SilentEvent.Load> { events ->
            events
              .flatMapLatest {
                flow<Int> { throw SilentFailure("fetch failed") }.anchorErrors()
              }.recordEnd(ended, "load")
          }
        }

      anchor.whileSubscribed {
        anchor.emit { SilentEvent.Load(fail = true) }
        ended.awaitSize(1)

        assertEquals(listOf<String?>("fetch failed"), defects.value)
      }
    }

  @Test
  fun `a defect handler that throws inside an anchor action followed by anchorErrors is invoked once`(): Unit =
    runBlocking {
      val defects = MutableStateFlow<List<String?>>(emptyList())
      val ended = MutableStateFlow<List<String>>(emptyList())
      val anchor =
        subscribedAnchor(defect = throwingDefect(defects)) {
          connect<SilentEvent.Load> { events ->
            events
              .flatMapLatest { event ->
                flowOf(event).anchor { throw SilentFailure("action failed") }.anchorErrors()
              }.recordEnd(ended, "load")
          }
        }

      anchor.whileSubscribed {
        anchor.emit { SilentEvent.Load(fail = true) }
        ended.awaitSize(1)

        assertEquals(listOf<String?>("action failed"), defects.value)
      }
    }

  @Test
  fun `an exception that wraps an escaped one is routed as a new failure`(): Unit =
    runBlocking {
      val defects = MutableStateFlow<List<String?>>(emptyList())
      val anchor =
        subscribedAnchor(
          defect = { e ->
            defects.update { it + e.message }
            if (e is SilentFailure) throw IllegalStateException("defect handler failed")
          },
        ) {
          connect<SilentEvent.Load> { events ->
            events
              .anchor { throw SilentFailure("action failed") }
              .catch { e -> throw WrappedFailure("wrapped", e) }
          }
        }

      anchor.whileSubscribed {
        anchor.emit { SilentEvent.Load(fail = true) }

        assertEquals(listOf<String?>("action failed", "wrapped"), defects.awaitSize(2))
      }
    }

  @Test
  fun `a throwing defect handler in an executed action runs once and its exception escapes`(): Unit =
    runBlocking {
      val defects = MutableStateFlow<List<String?>>(emptyList())
      val anchor = createAnchor(defect = throwingDefect(defects))

      val (_, escaped) = anchor.executeMirror { throw SilentFailure("action failed") }

      assertEquals(
        Pair(listOf<String?>("action failed"), "defect handler failed"),
        Pair(defects.value, escaped?.message),
      )
    }

  @Test
  fun `an onDomainError that throws is routed to defect once and the listener survives`(): Unit =
    runBlocking {
      val loads = MutableStateFlow<List<Boolean>>(emptyList())
      val defects = MutableStateFlow<List<String?>>(emptyList())
      val ended = MutableStateFlow<List<String>>(emptyList())
      val anchor =
        subscribedAnchor(
          onDomainError = { throw IllegalStateException("onDomainError failed") },
          defect = { e -> defects.update { it + e.message } },
        ) {
          connect<SilentEvent.Load> { events ->
            events
              .anchor { event ->
                if (event.fail) raise(TestError.NotFound)
                loads.update { it + event.fail }
              }.recordEnd(ended, "load")
          }
        }

      anchor.whileSubscribed {
        anchor.emit { SilentEvent.Load(fail = true) }
        anchor.emit { SilentEvent.Load(fail = false) }
        withTimeoutOrNull(1_000) { loads.first { it.isNotEmpty() } }

        assertEquals(
          Triple(listOf(false), listOf<String?>("onDomainError failed"), emptyList()),
          Triple(loads.value, defects.value, ended.value),
        )
      }
    }
}
