package dev.kioba.anchor.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.kioba.anchor.Anchor
import dev.kioba.anchor.AnchorScope
import dev.kioba.anchor.Effect
import dev.kioba.anchor.Signal
import dev.kioba.anchor.SignalProvider
import dev.kioba.anchor.ViewState
import dev.kioba.anchor.internal.AnchorRuntime
import dev.kioba.anchor.internal.safeExecute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Hosts an anchor for the lifetime of a ViewModel and starts it once:
 * `init` runs first, as a job of its own, then subscriptions start.
 *
 * Events emitted before subscriptions start, by `init` or by actions that
 * run meanwhile, are queued. Each `connect` handler receives `Created`, by
 * which time `init` has finished, then the queued events in order, then
 * later events. [dev.kioba.anchor.SubscriptionAnchor.emit] spells out the
 * details.
 *
 * Subscriptions start however `init` ends. A domain error or defect in
 * `init` or in the `subscriptions` block is routed to `onDomainError` or
 * `defect`, as it is for an action: a `withTimeout` that expires inside
 * `init` goes to `defect`, and so does a `raise()` with no `onDomainError`,
 * as a [dev.kioba.anchor.DomainDefectException]. With no `defect`, such a
 * cancellation, or a `raise()` with neither handler, ends `init` silently.
 * With no handler, any other failure in either is reported like a failing
 * action: it crashes on Android and iOS, and is logged on desktop. An unhandled
 * failure inside a `connect` handler's flow ends that handler silently; the
 * others keep running.
 *
 * An `init` that never returns never starts subscriptions, and clearing the
 * ViewModel while `init` runs keeps subscriptions from starting. Once the
 * ViewModel is cleared, `emit {}` drops its events.
 */
public class ContainerViewModel<R, S, Err>
  @PublishedApi
  internal constructor(
    internal val anchor: AnchorRuntime<R, S, Err>,
  ) : ViewModel(),
    AnchorScope<R, S>
  where
        R : Effect,
        S : ViewState,
        Err : Any {
  public val viewState: StateFlow<S>
    get() = anchor.viewState

  public val signals: Flow<SignalProvider>
    get() = anchor.signals

  /**
   * Signals accepted by [accepts]. Signals posted while no accepting collector was
   * attached are held and delivered once to the first accepting collector.
   * Used by `HandleSignal`; prefer that in Compose code.
   */
  public fun signalsMatching(
    accepts: (Signal) -> Boolean,
  ): Flow<SignalProvider> =
    anchor.signalsMatching(accepts)

  override fun execute(
    block: suspend Anchor<R, S, *>.() -> Unit,
  ) {
    launchAction {
      @Suppress("UNCHECKED_CAST")
      anchor.block()
    }
  }

  /**
   * Launches [block] on `viewModelScope` with `Dispatchers.Default`, inside the
   * anchor's error boundary, as a job of its own. A failure it does not handle
   * is reported like any uncaught coroutine failure and never cancels a
   * sibling job.
   */
  private fun launchAction(
    block: suspend () -> Unit,
  ): Job =
    viewModelScope.launch(Dispatchers.Default) {
      safeExecute(anchor, anchor.onDomainError, anchor.defect) {
        block()
      }
    }

  init {
    viewModelScope.launch(Dispatchers.Default) {
      try {
        launchAction { anchor.consumeInitial() }.join()
        safeExecute(anchor, anchor.onDomainError, anchor.defect) {
          anchor.subscribe()
        }
      } finally {
        anchor.closeEvents()
      }
    }
  }
}
