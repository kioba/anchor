package dev.kioba.anchor.internal

import dev.kioba.anchor.Signal
import dev.kioba.anchor.SignalProvider
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Signal delivery with hold-until-accepted semantics.
 *
 * A posted signal goes live to every attached collector that accepts it. If none does, it is held (at most
 * [capacity], oldest dropped) and handed once to the first accepting collector that attaches. Delivered signals are
 * never replayed. [capacity] also sizes the buffer of each live stream.
 *
 * [signals] serves accept-all collectors and [signalsMatching] type-filtered ones. One lock guards the held
 * signals, the typed acceptors and the live-or-hold decision, so a signal is either held or live, never both. The
 * lock is never held while suspended: a collector's slot is registered before it asks for the lock to drain, so a
 * [post] that waited on a full live buffer while holding the lock could be waiting on that very collector.
 *
 * Launches no coroutines of its own (Kotlin/Native: no unsupervised failures).
 */
internal class SignalBus(
  private val capacity: Int = HELD_CAPACITY,
) {
  private val lock = Mutex()
  private val held = ArrayDeque<SignalProvider>()
  private val typedAcceptors = mutableListOf<(Signal) -> Boolean>()
  private val raw = MutableSharedFlow<SignalProvider>(extraBufferCapacity = capacity)
  private val typed = MutableSharedFlow<SignalProvider>(extraBufferCapacity = capacity)

  /**
   * Delivers [provider] to the attached collectors that accept it, or holds it if none does.
   *
   * The live-or-hold decision is taken under the lock, the emit after releasing it: the collectors counted under the
   * lock are subscribed already, so the emit still reaches them. The exception is a collector that detaches in
   * between. A typed collector frees its slot before it can take the lock to unregister, so a post in that window
   * goes live to nobody and the signal is lost with the detaching collector, as the public contract states.
   *
   * Suspends while a collector of the stream it emits to is [capacity] signals behind (that stream's buffer is
   * shared by all of its collectors, whatever they accept); never suspends to wait for a collector to attach.
   */
  suspend fun post(
    provider: SignalProvider,
  ) {
    val signal = provider.provide()
    var toRaw = false
    var toTyped = false
    lock.withLock {
      toRaw = raw.subscriptionCount.value > 0
      toTyped = typedAcceptors.any { accepts -> accepts(signal) }
      if (!toRaw && !toTyped) {
        if (held.size == capacity) held.removeFirst()
        held.addLast(provider)
      }
    }
    if (toRaw) raw.emit(provider)
    if (toTyped) typed.emit(provider)
  }

  /** Accept-all stream; the first collector drains everything held. */
  val signals: SharedFlow<SignalProvider> =
    raw.asSharedFlow().onSubscription {
      val drained = lock.withLock { held.toList().also { held.clear() } }
      handOver(drained)
    }

  /**
   * Type-filtered stream; drains only held signals it [accepts].
   *
   * On completion the collection removes only its own registration, and only if it got that far: another
   * collector may have registered an equal acceptor (the same non-capturing lambda), which must stay.
   */
  fun signalsMatching(
    accepts: (Signal) -> Boolean,
  ): Flow<SignalProvider> =
    flow {
      var registered = false
      try {
        typed
          .onSubscription {
            val drained =
              lock.withLock {
                typedAcceptors += accepts
                registered = true
                val (match, rest) = held.partition { accepts(it.provide()) }
                held.clear()
                held.addAll(rest)
                match
              }
            handOver(drained)
          }.filter { accepts(it.provide()) }
          .collect { emit(it) }
      } finally {
        if (registered) {
          withContext(NonCancellable) { lock.withLock { typedAcceptors.remove(accepts) } }
        }
      }
    }

  /**
   * Emits the [drained] held signals in order. If the collection stops part-way, for example because its lifecycle
   * fell below STARTED while a handler was running or because it only wanted the `first()` one, the signals it had
   * not reached yet go back to the front of the held queue for the next accepting collector. The signal being
   * handled when it stopped counts as delivered.
   */
  private suspend fun FlowCollector<SignalProvider>.handOver(
    drained: List<SignalProvider>,
  ) {
    var next = 0
    try {
      while (next < drained.size) emit(drained[next++])
    } finally {
      if (next < drained.size) {
        withContext(NonCancellable) {
          lock.withLock {
            held.addAll(0, drained.subList(next, drained.size))
            while (held.size > capacity) held.removeFirst()
          }
        }
      }
    }
  }

  internal companion object {
    const val HELD_CAPACITY: Int = 64
  }
}
