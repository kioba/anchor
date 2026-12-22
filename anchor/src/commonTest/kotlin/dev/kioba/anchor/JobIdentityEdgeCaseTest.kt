package dev.kioba.anchor

import dev.kioba.anchor.internal.AnchorRuntime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Tests edge cases where job identity comparison might behave unexpectedly.
 *
 * They run on `runTest`'s virtual time, so the timing windows below (such as
 * "10ms before job 1 finishes") are exact rather than best-effort.
 */
class JobIdentityEdgeCaseTest {
  private fun createTestAnchor(): AnchorRuntime<EmptyEffect, TestState, Nothing> =
    AnchorRuntime(
      initialState = { TestState(value = 0) },
      effectScope = { EmptyEffect },
      init = null,
      subscriptions = null,
    )

  /**
   * Each of the 50 calls cancels its predecessor before that one runs, so only the
   * latest block completes, and no entry is left behind.
   */
  @Test
  fun `rapid fire cancellable calls - cleanup race condition test`() =
    runTest {
      val anchor = createTestAnchor()
      val jobsCompleted = mutableListOf<Int>()

      val callers =
        List(50) { i ->
          launch {
            anchor.cancellable("rapid-test") {
              delay(5)
              jobsCompleted.add(i)
            }
          }
        }

      callers.joinAll()

      println("Jobs completed: ${jobsCompleted.size}")
      println("Jobs map size: ${anchor.jobs.size}")
      println("Jobs map contents: ${anchor.jobs.keys}")

      assertEquals(listOf(49), jobsCompleted, "Only the latest call should complete")

      assertEquals(
        0,
        anchor.jobs.size,
        "Jobs map should be empty. If not, identity comparison is broken! " +
          "Completed: ${jobsCompleted.size}, Map size: ${anchor.jobs.size}",
      )
    }

  @Test
  fun `sequential cancellable with same key - verify no accumulation`() =
    runTest {
      val anchor = createTestAnchor()

      repeat(100) { i ->
        anchor.cancellable("sequential-$i") {
          delay(5)
        }
      }

      println("After 100 sequential calls - Jobs map size: ${anchor.jobs.size}")

      assertEquals(
        0,
        anchor.jobs.size,
        "All jobs should be cleaned up. Size: ${anchor.jobs.size}",
      )
    }

  @Test
  fun `nested cancellable calls - different keys`() =
    runTest {
      val anchor = createTestAnchor()

      anchor.cancellable("outer") {
        delay(10)
        anchor.cancellable("inner") {
          delay(10)
        }
      }

      println("After nested calls - Jobs map size: ${anchor.jobs.size}")

      assertEquals(
        0,
        anchor.jobs.size,
        "Both outer and inner jobs should be cleaned up. Size: ${anchor.jobs.size}",
      )
    }

  /**
   * Job 1 is cut short 10ms before it would finish, by a second call on the same
   * key. By the time job 2's block runs, job 1 is cancelled and has finished, and
   * whatever cleanup it ran must have left job 2's entry in place.
   */
  @Test
  fun `job cleanup race - job completes while new one starts`() =
    runTest {
      val anchor = createTestAnchor()
      val job1Started = CompletableDeferred<Unit>()
      val job1NearComplete = CompletableDeferred<Unit>()
      var job2EntryKept = false

      launch {
        anchor.cancellable("race") {
          job1Started.complete(Unit)
          delay(50)
          job1NearComplete.complete(Unit)
        }
      }

      job1Started.await()
      delay(40)

      anchor.cancellable("race") {
        job2EntryKept = "race" in anchor.jobs
        delay(10)
      }

      println("After race condition test - Jobs map size: ${anchor.jobs.size}")
      println("Jobs map: ${anchor.jobs}")

      assertFalse(job1NearComplete.isCompleted, "Job 1 should be cancelled 10ms before it finishes")

      assertTrue(job2EntryKept, "Job 1's cleanup must not remove job 2's entry")
      assertEquals(
        0,
        anchor.jobs.size,
        "Should be empty after both jobs complete. Size: ${anchor.jobs.size}",
      )
    }
}
