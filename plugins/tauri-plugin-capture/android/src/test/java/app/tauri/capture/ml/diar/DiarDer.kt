package app.tauri.capture.ml.diar

/**
 * T3 S8 (test-only): DER scorer ported from
 * `scripts/ml-bench/diar/diar_common.py`: frame-based (10 ms)
 * NIST-style diarization error rate with the optimal global
 * hyp->ref mapping (brute-force assignment: DER depends only on the
 * optimum total overlap, so tie-breaking cannot change it) and
 * collar handling identical to the bench.
 */
object DiarDer {

  data class Result(
    val der: Double,
    val miss: Double,
    val fa: Double,
    val confusion: Double,
    val total: Double
  )

  private const val FRAME = 0.01

  fun der(
    ref: List<Triple<Double, Double, String>>,
    hyp: List<Triple<Double, Double, String>>,
    collar: Double = 0.0
  ): Result {
    if (ref.isEmpty()) {
      val hypTime = hyp.sumOf { maxOf(0.0, it.second - it.first) }
      return Result(if (hypTime > 0) 1.0 else 0.0, 0.0, hypTime, 0.0, 0.0)
    }
    val refSpk = ref.map { it.third }.toSortedSet().toList()
    val hypSpk = hyp.map { it.third }.toSortedSet().toList()
    val end = (ref + hyp).maxOf { it.second } + FRAME
    val n = Math.ceil(end / FRAME - 1e-9).toInt()
    val rIdx = refSpk.withIndex().associate { it.value to it.index }
    val hIdx = hypSpk.withIndex().associate { it.value to it.index }

    fun fill(segs: List<Triple<Double, Double, String>>, idx: Map<String, Int>): Array<BooleanArray> {
      val mat = Array(n) { BooleanArray(idx.size) }
      for ((s, e, spk) in segs) {
        val c = idx[spk] ?: continue
        val a = maxOf(0, Math.floor(s / FRAME + 1e-6).toInt())
        val b = minOf(n, maxOf(a + 1, Math.ceil(e / FRAME - 1e-6).toInt()))
        for (i in a until b) mat[i][c] = true
      }
      return mat
    }

    var r = fill(ref, rIdx)
    var h = if (hypSpk.isEmpty()) Array(n) { BooleanArray(0) } else fill(hyp, hIdx)

    var scored = BooleanArray(n) { true }
    if (collar > 0) {
      val bounds = mutableListOf<Double>()
      for ((s, e, _) in ref) {
        bounds.add(s)
        bounds.add(e)
      }
      for (f in 0 until n) {
        var dist = Double.POSITIVE_INFINITY
        for (bnd in bounds) {
          val d = Math.abs(f - bnd / FRAME)
          if (d < dist) dist = d
        }
        scored[f] = dist * FRAME >= collar - 1e-9
      }
    }
    val keep = scored.indices.filter { scored[it] }
    r = keep.map { r[it] }.toTypedArray()
    h = keep.map { h[it] }.toTypedArray()
    val m = keep.size

    val nr = refSpk.size
    val nh = hypSpk.size
    val overlap = Array(nr) { DoubleArray(nh) }
    for (i in 0 until m) {
      for (a in 0 until nr) {
        if (!r[i][a]) continue
        for (b in 0 until nh) {
          if (h[i][b]) overlap[a][b] += FRAME
        }
      }
    }

    val mapping = bestMapping(overlap, nr, nh)

    val hmapped = Array(m) { BooleanArray(nr) }
    val unmapped = BooleanArray(m)
    for (jj in 0 until nh) {
      val dest = mapping[jj]
      for (i in 0 until m) {
        if (!h[i][jj]) continue
        if (dest == null) unmapped[i] = true else hmapped[i][dest] = true
      }
    }

    var refTime = 0.0
    var miss = 0.0
    var fa = 0.0
    var refBoth = 0.0
    var correct = 0.0
    for (i in 0 until m) {
      val ra = r[i].any { it }
      val ha = h[i].any { it }
      val rc = r[i].count { it }
      refTime += rc * FRAME
      if (!ha) miss += rc * FRAME
      if (ha && !ra) fa += FRAME
      if (ra && ha) {
        refBoth += rc * FRAME
        for (a in 0 until nr) {
          if (r[i][a] && hmapped[i][a]) correct += FRAME
        }
      }
    }
    val confusion = refBoth - correct
    val denom = refTime
    val err = miss + fa + confusion
    return Result(if (denom > 0) err / denom else 0.0, miss, fa, confusion, denom)
  }

  /** hyp index -> ref index (only positive-overlap pairs); null = unmapped. */
  private fun bestMapping(overlap: Array<DoubleArray>, nr: Int, nh: Int): Array<Int?> {
    val n = maxOf(nr, nh)
    if (n == 0) return arrayOf()
    if (n > 8) {
      // Fallback that never triggers on bench interviews (<=3 speakers):
      // greedy best-overlap assignment.
      val used = BooleanArray(nr)
      return Array(nh) { jj ->
        var best = -1
        var bestW = 0.0
        for (ii in 0 until nr) {
          if (!used[ii] && overlap[ii][jj] > bestW) {
            bestW = overlap[ii][jj]
            best = ii
          }
        }
        if (best >= 0) used[best] = true
        if (best >= 0) best else null
      }
    }
    val perm = IntArray(n) { it }
    var bestW = Double.NEGATIVE_INFINITY
    var best: IntArray? = null
    do {
      var w = 0.0
      for (jj in 0 until nh) {
        val ii = perm[jj]
        if (ii < nr) w += overlap[ii][jj]
      }
      if (w > bestW) {
        bestW = w
        best = perm.copyOf()
      }
    } while (nextPermutation(perm))
    val b = best ?: return Array(nh) { null }
    return Array(nh) { jj ->
      val ii = b[jj]
      if (ii < nr && overlap[ii][jj] > 0) ii else null
    }
  }

  private fun nextPermutation(p: IntArray): Boolean {
    var i = p.size - 2
    while (i >= 0 && p[i] >= p[i + 1]) i--
    if (i < 0) return false
    var j = p.size - 1
    while (p[j] <= p[i]) j--
    val t = p[i]
    p[i] = p[j]
    p[j] = t
    var l = i + 1
    var r = p.size - 1
    while (l < r) {
      val u = p[l]
      p[l] = p[r]
      p[r] = u
      l++
      r--
    }
    return true
  }
}
