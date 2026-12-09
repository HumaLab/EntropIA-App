package app.tauri.capture.ml.diar

/**
 * T3 S4: `FastClustering` port from sherpa-onnx v2.0.3
 * (`fast-clustering.cc` over fastcluster complete linkage).
 *
 * - Rows are L2-normalized, distances are `max(0, 1 - cosine)`.
 * - Agglomerative complete linkage (cluster distance = max pairwise
 *   distance), closest pair merged first; ties go to the lowest
 *   cluster indexes (deterministic; fastcluster may break exact ties
 *   differently, which end-to-end parity absorbs).
 * - `numClusters > 0` cuts to that many clusters (`cutree_k`;
 *   k >= n yields one cluster per embedding); otherwise merges with
 *   height <= [threshold] stay together (`cutree_cdist`).
 * - [clusterPartial] replicates `ClusterEmbeddings`' reliability
 *   split (without silhouettes, which the bench disables): only
 *   embeddings with at least [minSamples] clean samples are
 *   clustered; the rest join the closest cluster centroid by cosine
 *   similarity, and reliably clustered rows keep their own labels.
 * - Distances use a condensed `FloatArray` (n(n-1)/2, as in sherpa C++);
 *   above [MAX_DIRECT] rows consecutive blocks are clustered and only
 *   their L2-normalized mean centroids are linked (~32 MB per run).
 *
 * Pure Kotlin, deterministic. Output labels are renumbered by order
 * of first appearance; DER is invariant to that numbering.
 */
object DiarCluster {

  const val MAX_DIRECT = 4000 // max rows per direct run: 4000*3999/2 floats (~32 MB)
  class Cancelled : RuntimeException() // thrown when isCancelled fires; diarizer maps it to Err("cancelled")
  /** True when the last [cluster]/[clusterPartial] call used the block path. */
  var lastWasBlocked = false
    private set

  fun cluster(embeddings: Array<FloatArray>, numClusters: Int, threshold: Float, isCancelled: (() -> Boolean)? = null, onProgress: ((done: Int, total: Int) -> Unit)? = null): IntArray {
    lastWasBlocked = embeddings.size > MAX_DIRECT
    val n = embeddings.size
    if (n == 0) return IntArray(0)
    if (n == 1) return intArrayOf(0)
    return clusterNormalized(normalizeRows(embeddings), numClusters, threshold, isCancelled, onProgress)
  }

  private fun clusterNormalized(normed: Array<DoubleArray>, numClusters: Int, threshold: Float,
      isCancelled: (() -> Boolean)? = null, onProgress: ((done: Int, total: Int) -> Unit)? = null): IntArray {
    val n = normed.size
    if (n <= MAX_DIRECT) return cut(completeLinkage(normed, isCancelled, onProgress), n, numClusters, threshold)
    val labels = IntArray(n); val cents = mutableListOf<DoubleArray>(); var base = 0
    for (off in 0 until n step MAX_DIRECT) { if (isCancelled?.invoke() == true) throw Cancelled()
      val sub = normed.copyOfRange(off, minOf(off + MAX_DIRECT, n))
      val lab = cut(completeLinkage(sub, isCancelled, null), sub.size, numClusters, threshold)
      val k = (lab.maxOrNull() ?: 0) + 1; val sums = Array(k) { DoubleArray(normed[0].size) }
      for (i in lab.indices) { val r = normed[off + i]; val s = sums[lab[i]]; for (d in s.indices) s[d] += r[d]; labels[off + i] = base + lab[i] }
      for (s in sums) { var ss = 0.0; for (d in s.indices) ss += s[d] * s[d]; val iv = if (ss > 0) 1.0 / Math.sqrt(ss) else 0.0; for (d in s.indices) s[d] *= iv; cents.add(s) }
      base += k
    }
    if (cents.size == n) return labels // nothing merged anywhere; keep block-local labels
    val top = clusterNormalized(cents.toTypedArray(), numClusters, threshold, isCancelled, onProgress); for (i in labels.indices) labels[i] = top[labels[i]]; return labels
  }
  private fun cut(merges: List<Merge>, n: Int, numClusters: Int, threshold: Float): IntArray = if (numClusters > 0) cutK(merges, n, numClusters) else cutThreshold(merges, n, threshold.toDouble())

  fun clusterPartial(embeddings: Array<FloatArray>, sampleCounts: IntArray, minSamples: Int, numClusters: Int, threshold: Float,
      isCancelled: (() -> Boolean)? = null, onProgress: ((done: Int, total: Int) -> Unit)? = null): IntArray {
    lastWasBlocked = embeddings.size > MAX_DIRECT
    val n = embeddings.size
    if (n == 0) return IntArray(0)
    val keep = (0 until n).filter { sampleCounts[it] >= minSamples }
    if (keep.size == n || keep.size <= maxOf(2, numClusters)) {
      return cluster(embeddings, numClusters, threshold, isCancelled, onProgress)
    }
    val normed = normalizeRows(embeddings)
    val kept = Array(keep.size) { normed[keep[it]] }
    val keptLabels = clusterNormalized(kept, numClusters, threshold, isCancelled, onProgress)
    val dim = normed[0].size
    val k = (keptLabels.maxOrNull() ?: 0) + 1
    // Centroids are sums of the normalized kept rows (sherpa normalizes
    // only the similarity side, not the sums).
    val sums = Array(k) { DoubleArray(dim) }
    val counts = IntArray(k)
    for (i in keep.indices) {
      val c = keptLabels[i]
      val s = sums[c]
      val row = kept[i]
      for (d in 0 until dim) s[d] += row[d]
      counts[c]++
    }
    val labels = IntArray(n)
    for (i in 0 until n) { if (i % 64 == 0 && isCancelled?.invoke() == true) throw Cancelled()
      var best = 0
      var bestSim = Double.NEGATIVE_INFINITY
      for (c in 0 until k) {
        val sim = cosineToSum(normed[i], sums[c], counts[c])
        if (sim > bestSim) {
          bestSim = sim
          best = c
        }
      }
      labels[i] = best
    }
    for (i in keep.indices) labels[keep[i]] = keptLabels[i]
    return labels
  }

  private fun normalizeRows(m: Array<FloatArray>): Array<DoubleArray> {
    return Array(m.size) { r ->
      var s = 0.0
      for (v in m[r]) s += v * v
      val inv = if (s > 0) 1.0 / Math.sqrt(s) else 0.0
      DoubleArray(m[r].size) { c -> m[r][c] * inv }
    }
  }

  private fun cosineToSum(row: DoubleArray, sum: DoubleArray, count: Int): Double {
    if (count == 0) return Double.NEGATIVE_INFINITY
    var dot = 0.0
    var norm = 0.0
    for (d in row.indices) {
      dot += row[d] * sum[d]
      norm += sum[d] * sum[d]
    }
    if (norm <= 0) return Double.NEGATIVE_INFINITY
    return dot / Math.sqrt(norm)
  }

  /** One agglomerative step: representative leaves of the two merged clusters plus the merge height. */
  private data class Merge(val repA: Int, val repB: Int, val height: Double)

  private fun completeLinkage(normed: Array<DoubleArray>, isCancelled: (() -> Boolean)? = null,
      onProgress: ((done: Int, total: Int) -> Unit)? = null): List<Merge> {
    val n = normed.size
    val dist = FloatArray(n * (n - 1) / 2) // condensed upper-triangular cosine distances
    for (i in 0 until n) { if (isCancelled?.invoke() == true) throw Cancelled()
      for (j in i + 1 until n) { var dot = 0.0; for (d in normed[i].indices) dot += normed[i][d] * normed[j][d]; dist[i * n - i * (i + 1) / 2 + (j - i - 1)] = maxOf(0.0, 1.0 - dot).toFloat() }
    }
    fun idx(a: Int, b: Int): Int { val x = minOf(a, b); return x * n - x * (x + 1) / 2 + (maxOf(a, b) - x - 1) }
    // NN minima merge the same pair a full rescan would; only rows aimed at a merged cluster refresh.
    val alive = BooleanArray(n) { true }; val nn = IntArray(n); val nnD = FloatArray(n)
    fun refresh(x: Int) { nnD[x] = Float.POSITIVE_INFINITY; for (y in 0 until n) { if (y == x || !alive[y]) continue; val v = dist[idx(x, y)]; if (v < nnD[x]) { nnD[x] = v; nn[x] = y } } }
    for (x in 0 until n) refresh(x); val merges = mutableListOf<Merge>()
    var remaining = n; var done = 0
    while (remaining > 1) {
      var ax = -1; for (x in 0 until n) if (alive[x] && (ax < 0 || nnD[x] < nnD[ax])) ax = x
      val ap = minOf(ax, nn[ax]); val aq = maxOf(ax, nn[ax])
      merges.add(Merge(ap, aq, nnD[ax].toDouble()))
      alive[aq] = false; remaining--
      for (y in 0 until n) if (alive[y] && y != ap) dist[idx(ap, y)] = maxOf(dist[idx(ap, y)], dist[idx(aq, y)])
      refresh(ap)
      for (y in 0 until n) if (alive[y] && (nn[y] == ap || nn[y] == aq)) refresh(y)
      if (isCancelled?.invoke() == true) throw Cancelled()
      if (++done % 64 == 0 || remaining == 1) onProgress?.invoke(done, n - 1)
    }
    return merges
  }

  private fun cutThreshold(merges: List<Merge>, n: Int, threshold: Double): IntArray {
    val uf = UnionFind(n)
    for (m in merges) {
      if (m.height <= threshold) uf.union(m.repA, m.repB)
    }
    return relabel(uf, n)
  }

  private fun cutK(merges: List<Merge>, n: Int, k: Int): IntArray {
    if (k <= 1) return IntArray(n)
    if (k >= n) return IntArray(n) { it }
    val uf = UnionFind(n)
    for (i in 0 until n - k) {
      val m = merges[i]
      uf.union(m.repA, m.repB)
    }
    return relabel(uf, n)
  }

  private fun relabel(uf: UnionFind, n: Int): IntArray {
    val map = LinkedHashMap<Int, Int>()
    return IntArray(n) { i ->
      val root = uf.find(i)
      map.getOrPut(root) { map.size }
    }
  }

  private class UnionFind(n: Int) {
    private val parent = IntArray(n) { it }

    fun find(x: Int): Int {
      var r = x
      while (parent[r] != r) r = parent[r]
      var c = x
      while (parent[c] != r) {
        val nxt = parent[c]
        parent[c] = r
        c = nxt
      }
      return r
    }

    fun union(a: Int, b: Int) {
      parent[find(a)] = find(b)
    }
  }
}
