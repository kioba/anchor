package dev.kioba.anchor

import kotlin.coroutines.cancellation.CancellationException

/**
 * Short-circuits execution within an action.
 *
 * Extends [CancellationException] so it propagates correctly through coroutine
 * boundaries (`launch`/`join`/`cancellable`). The error boundary catches it
 * before any cancellation handling: it goes to `onDomainError`, or, when only
 * `defect` is configured, to `defect` as a [DomainDefectException]. With
 * neither handler it is rethrown and ends the caller silently.
 *
 * @property error The domain error value that was raised.
 * @property token Opaque identity token for scoped standalone [recover].
 *   `null` when raised from an [Anchor] (no scope boundary).
 */
public class RaisedException(
  public val error: Any,
  public val token: Any? = null,
) : CancellationException("Domain error raised: $error")

/**
 * Escalation that reaches the `defect` handler, bypassing domain error handling.
 *
 * Extends [RuntimeException] (not [CancellationException]) so it is NOT confused
 * with scope cancellation and reaches the outer `catch (e: Throwable)` in `execute`.
 *
 * @property error The domain error value that was escalated.
 */
public class DomainDefectException(
  public val error: Any,
) : RuntimeException("Domain defect: $error")
