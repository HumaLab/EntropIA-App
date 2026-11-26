package app.tauri.capture.ml

import java.util.concurrent.CompletableFuture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R3-001/R2-003 per-job holder registry: one [ModelJobs.Job] (future,
 * cancel flag, progress) per model id, removed only by its owner, so a
 * restarted download after cancel keeps its own flag and progress and a
 * stale finish never clears the new job. Pure JVM, no Android imports.
 */
class ModelJobsTest {

  @Test
  fun `start claims the slot and reports busy`() {
    val jobs = ModelJobs()
    assertFalse(jobs.isBusy("pp-lcnet-doc-ori"))
    val job = jobs.start("pp-lcnet-doc-ori")
    assertNotNull(job)
    job!!.future = CompletableFuture<Any?>()
    assertTrue(jobs.isBusy("pp-lcnet-doc-ori"))
  }

  @Test
  fun `second start while live is rejected`() {
    val jobs = ModelJobs()
    val first = jobs.start("pp-lcnet-doc-ori")!!
    first.future = CompletableFuture<Any?>()
    assertNull(jobs.start("pp-lcnet-doc-ori"))
  }

  @Test
  fun `cancel flags the old job and frees the slot for a restart`() {
    val jobs = ModelJobs()
    val old = jobs.start("pp-lcnet-doc-ori")!!
    old.future = CompletableFuture<Any?>()
    old.bytesDone = 10L
    val dropped = jobs.cancel("pp-lcnet-doc-ori")
    assertSame(old, dropped)
    assertTrue(old.cancel.get())
    assertFalse(jobs.isBusy("pp-lcnet-doc-ori"))
    // A restart right after cancel gets a fresh holder.
    val fresh = jobs.start("pp-lcnet-doc-ori")
    assertNotNull(fresh)
  }

  @Test
  fun `cancel then restart keeps the new job flag and progress`() {
    val jobs = ModelJobs()
    val old = jobs.start("pp-lcnet-doc-ori")!!
    old.future = CompletableFuture<Any?>()
    old.bytesDone = 10L
    old.totalBytes = 100L
    jobs.cancel("pp-lcnet-doc-ori")

    val fresh = jobs.start("pp-lcnet-doc-ori")!!
    assertFalse("a restarted job starts uncancelled", fresh.cancel.get())
    fresh.future = CompletableFuture<Any?>()
    fresh.bytesDone = 50L
    fresh.totalBytes = 100L

    // The stale old task settling must not clear the new holder.
    jobs.finish("pp-lcnet-doc-ori", old)
    assertSame(fresh, jobs.get("pp-lcnet-doc-ori"))
    assertEquals(50L, jobs.get("pp-lcnet-doc-ori")!!.bytesDone)
    assertFalse(fresh.cancel.get())
    assertTrue(jobs.isBusy("pp-lcnet-doc-ori"))
  }

  @Test
  fun `finish of the old job does not remove the new one`() {
    val jobs = ModelJobs()
    val old = jobs.start("pp-lcnet-doc-ori")!!
    old.future = CompletableFuture<Any?>().also { it.complete(null) }
    // Slot freed by completion: a new download claims it with its own holder.
    val fresh = jobs.start("pp-lcnet-doc-ori")
    assertNotNull(fresh)
    // The old task's finally runs late: identity guard keeps the new job.
    assertFalse(jobs.finish("pp-lcnet-doc-ori", old))
    assertSame(fresh, jobs.get("pp-lcnet-doc-ori"))
  }

  @Test
  fun `finish by the owner removes the slot`() {
    val jobs = ModelJobs()
    val job = jobs.start("pp-lcnet-doc-ori")!!
    job.future = CompletableFuture<Any?>().also { it.complete(null) }
    assertTrue(jobs.finish("pp-lcnet-doc-ori", job))
    assertNull(jobs.get("pp-lcnet-doc-ori"))
    assertFalse(jobs.isBusy("pp-lcnet-doc-ori"))
  }

  @Test
  fun `cancel of an idle id is a harmless null`() {
    val jobs = ModelJobs()
    assertNull(jobs.cancel("pp-lcnet-doc-ori"))
  }
}
