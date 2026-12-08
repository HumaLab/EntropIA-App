package app.tauri.capture.ml

/**
 * T58 S4/S8: serializes the post-capture UVDoc stage (one dewarp at a
 * time, a queue, not parallel). L127: three parallel EntropiaDewarp
 * threads plus OCR blew the 251 MB heap, one 2007x2926x4 output
 * bitmap per thread. The plugin holds exactly one shared instance
 * (see `CapturePlugin.dewarpGate`) and every dewarp runs inside
 * [run], so manual flattens and background auto-correct flattens
 * share the same permit without serializing unrelated light work
 * (the geometric `ImageEdit.apply` stays parallel, as does OCR).
 *
 * Waiting on the gate is uninterruptible on purpose: queueing must
 * never turn into a flatten failure (S6). Only a real flatten
 * failure falls back (best-effort auto path) or rejects (manual
 * path), exactly like before. Each job still resolves its own caller
 * with its own result and log line; no ordering promise is added
 * (the default non-fair permit keeps today's race, minus the
 * overlap). Never throws except for the block's own failure, and a
 * throwing block always releases the permit for the next job.
 */
class DewarpGate {
  // Visible for the inline [run] only (never touched directly).
  @PublishedApi internal val permits = java.util.concurrent.Semaphore(1)

  // Inline so callers keep their early `return`s (e.g. the
  // `?: return null` fallbacks inside `flattenDerived`): a non-local
  // return still runs the `finally` and releases the permit.
  inline fun <T> run(block: () -> T): T {
    permits.acquireUninterruptibly()
    try {
      return block()
    } finally {
      permits.release()
    }
  }
}
