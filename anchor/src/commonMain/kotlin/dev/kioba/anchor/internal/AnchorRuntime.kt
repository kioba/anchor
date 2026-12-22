package dev.kioba.anchor.internal

import dev.kioba.anchor.Anchor
import dev.kioba.anchor.AnchorSink
import dev.kioba.anchor.DomainDefectException
import dev.kioba.anchor.Effect
import dev.kioba.anchor.ErrorScope
import dev.kioba.anchor.Event
import dev.kioba.anchor.RaisedException
import dev.kioba.anchor.Signal
import dev.kioba.anchor.SignalProvider
import dev.kioba.anchor.SignalScope
import dev.kioba.anchor.SubscriptionScope
import dev.kioba.anchor.SubscriptionsScope
import dev.kioba.anchor.ViewState
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

@PublishedApi
internal class AnchorRuntime<R, S, Err>(
  val initialState: () -> S,
  val effectScope: () -> R,
  internal val init: (suspend Anchor<R, S, Err>.() -> Unit)? = null,
  internal val subscriptions: (suspend SubscriptionsScope<R, S, Err>.() -> Unit)? = null,
  internal val onDomainError: (suspend ErrorScope<R, S>.(Err) -> Unit)? = null,
  internal val defect: (suspend ErrorScope<R, S>.(Throwable) -> Unit)? = null,
) : AnchorSink<R, S, Err>()
  where
        R : Effect,
        S : ViewState,
        Err : Any {
  @PublishedApi
  @Suppress("ktlint:standard:backing-property-naming", "PropertyName")
  internal val _viewState: MutableStateFlow<S> = MutableStateFlow(initialState())

  internal val signalBus: SignalBus = SignalBus()

  /**
   * Every `emit {}` goes through this channel, in call order. Nothing reads
   * it until [subscribe] has created the handlers' inboxes and launched the
   * forwarder, so the events `init` emits, and any emitted by actions before
   * then, wait here. Its one reader keeps the order without a lock. It is
   * closed, and emptied, when [subscribe] ends: the `subscriptions` block
   * threw, or subscriptions were torn down. `emit {}` then drops events,
   * since no handler can receive them.
   */
  private val events: Channel<Event> = Channel(EVENT_BUFFER_CAPACITY)

  /**
   * The [cancellable] state of each key that has an unfinished call. Guarded
   * by [jobsMutex].
   */
  @PublishedApi
  internal val jobs: MutableMap<Any, CancellableSlot> = mutableMapOf()

  /**
   * Guards [jobs]. It is held only for non-suspending bookkeeping, never
   * across a join, so a slow job on one key cannot delay [cancellable] on
   * another key.
   */
  private val jobsMutex = Mutex()

  internal val effect = effectScope()

  override val viewState: StateFlow<S> = _viewState.asStateFlow()

  override val signals: SharedFlow<SignalProvider> = signalBus.signals

  internal fun signalsMatching(
    accepts: (Signal) -> Boolean,
  ): Flow<SignalProvider> =
    signalBus.signalsMatching(accepts)

  internal suspend fun consumeInitial() {
    init?.invoke(this@AnchorRuntime)
  }

  /**
   * Runs the `subscriptions` block and returns its `connect()` handlers, each
   * with its own inbox, and each flow wrapped so a failure it does not handle
   * is routed to `onDomainError` / `defect`.
   */
  private suspend fun handlers(): List<InboxedFlow> =
    SubscriptionsScope<R, S, Err>(
      anchor = this@AnchorRuntime,
      effect = effect,
      onDomainError = onDomainError,
      defect = defect,
    ).also { scope ->
      subscriptions?.invoke(scope)
    }.handlers
      .map { handler ->
        InboxedFlow(
          inbox = handler.inbox,
          flow =
            handler.flow
              .catch { e ->
                if (isHandledEscape(e)) throw e
                safeExecute(this@AnchorRuntime, onDomainError, defect) {
                  throw e
                }
              }.onCompletion { handler.inbox.close() },
        )
      }

  /**
   * Runs the `subscriptions` block, which gives every `connect()` handler an
   * inbox, then collects every handler and, after them, the forwarder, until
   * the calling coroutine is cancelled. The forwarder moves every event from
   * the [events] channel into every inbox, in order: first the ones emitted
   * before now, then later ones. It goes last, so every handler that collects
   * its events directly is already reading when delivery starts.
   *
   * Each handler receives [dev.kioba.anchor.Created], then every event delivered to its inbox,
   * however late it starts collecting, as long as its inbox did not fill up
   * before then. A handler that ends, by completing or failing, ends alone:
   * its inbox is closed and emptied, and delivery to the others carries on.
   * When the block throws, or this is cancelled, the [events] channel is
   * closed and emptied, and later `emit {}` calls drop their events.
   */
  suspend fun subscribe() {
    try {
      val handlers = handlers()
      val forwarder =
        events
          .receiveAsFlow()
          .onEach { event -> handlers.forEach { it.inbox.deliver(event) } }
      (handlers.map { it.flow } + forwarder).collectSupervised()
    } finally {
      closeEvents()
    }
  }

  /**
   * Closes and empties the [events] channel once no handler can ever receive
   * an event: subscriptions ended, or never started because the anchor was
   * torn down first. Later `emit {}` calls drop their events. Safe to call
   * more than once.
   */
  internal fun closeEvents() {
    events.close()
    events.drain()
  }

  override val state: S
    get() = _viewState.value

  override fun reduce(
    reducer: S.() -> S,
  ): Unit =
    _viewState.update(reducer)

  override fun raise(
    error: Err,
  ): Nothing =
    throw RaisedException(error)

  override fun orDie(
    error: Err,
  ): Nothing =
    throw DomainDefectException(error)

  override suspend fun <T> effect(
    coroutineContext: CoroutineContext,
    block: suspend R.() -> T,
  ): T =
    withContext(coroutineContext) {
      effect.block()
    }

  /**
   * Executes a cancellable operation identified by [key].
   *
   * If a previous operation with the same key is still running, it will be cancelled,
   * and the new operation starts only after the previous one has completed. This is
   * useful for debouncing operations like search queries where only the latest request
   * should run.
   *
   * Each key keeps two jobs in its [CancellableSlot]: the newest call's job, which the
   * next call cancels, and the job whose block is running or still finishing after its
   * cancellation, which the next call waits for. A job waits for that running job, then
   * takes over the running place under [jobsMutex], but only if it is still active. A
   * call that was superseded while it waited is cancelled by then, so it never runs its
   * block and nobody has to wait for it. At most one block per key runs at a time, even
   * when a waiting caller is cancelled, and every call only touches its own key's slot.
   *
   * [jobsMutex] is held only for that bookkeeping, never across a join, so a slow or
   * non-cooperative job on one key never delays a call on another key.
   *
   * Memory-safe: the caller releases its job's place when the call ends, however it
   * ends, and the slot is removed once it holds no job. The release runs in the caller
   * and not in the job, because a job cancelled before it starts never runs its own
   * code. It is non-cancellable, so a caller cancelled while it waits for the lock
   * still releases.
   *
   * A [RaisedException] thrown by [block] is rethrown after the job is joined: it is a
   * cancellation, so `join()` completes normally, but the domain error must still reach
   * the caller.
   *
   * @param key Identifier for this cancellable operation. Operations with the same
   *        key will cancel each other.
   * @param block The operation to execute. If a previous operation with the same key
   *        is running, it will be cancelled, and this block starts after it has completed.
   */
  override suspend fun cancellable(
    key: Any,
    block: suspend Anchor<R, S, Err>.() -> Unit,
  ) {
    var job: Job? = null
    var raised: RaisedException? = null
    try {
      coroutineScope {
        val launched =
          jobsMutex.withLock {
            val slot = jobs.getOrPut(key) { CancellableSlot() }
            slot.latest?.cancel()
            val previous = slot.running?.also { it.cancel() }
            launch {
              previous?.join()
              jobsMutex.withLock {
                ensureActive()
                slot.running = coroutineContext.job
              }
              try {
                block()
              } catch (e: RaisedException) {
                raised = e
                throw e
              }
            }.also { slot.latest = it }
          }
        job = launched
        launched.join()
      }
    } finally {
      job?.let { finished ->
        withContext(NonCancellable) {
          jobsMutex.withLock { release(key, finished) }
        }
      }
    }
    raised?.let { throw it }
  }

  /**
   * Clears [job] from [key]'s slot, and removes the slot once it holds no job.
   * Call with [jobsMutex] held.
   */
  private fun release(
    key: Any,
    job: Job,
  ) {
    val slot = jobs[key] ?: return
    if (slot.latest === job) slot.latest = null
    if (slot.running === job) slot.running = null
    if (slot.latest == null && slot.running == null) jobs.remove(key)
  }

  override suspend fun post(
    block: SignalScope.() -> Signal,
  ) {
    val signal = SignalScope.block()
    signalBus.post(SignalProvider { signal })
  }

  override suspend fun emit(
    block: SubscriptionScope.() -> Event,
  ) {
    val event = SubscriptionScope.block()
    try {
      events.send(event)
    } catch (_: ClosedSendChannelException) {
    }
  }
}

/**
 * The [AnchorRuntime.cancellable] state of one key. Read and written only
 * under the runtime's jobs mutex.
 */
@PublishedApi
internal class CancellableSlot {
  /** The newest call's job. The next call for the key cancels it. */
  var latest: Job? = null

  /**
   * The job whose block is running, or still finishing after it was
   * cancelled. The next call for the key waits for it.
   */
  var running: Job? = null
}
