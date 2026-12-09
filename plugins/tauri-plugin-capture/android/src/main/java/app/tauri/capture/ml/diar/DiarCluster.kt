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
 *
 * Pure Kotlin, deterministic. Output labels are renumbered by order
 * of first appearance; DER is invariant to that numbering.
 */
object DiarCluster {

  fun cluster(embeddings: Array<FloatArray>, numClusters: Int, threshold: Float): IntArray {
    val n = embeddings.size
    if (n == 0) return IntArray(0)
    if (n == 1) return intArrayOf(0)
    return clusterNormalized(normalizeRows(embeddings), numClusters, threshold)
  }

  private fun clusterNormalized(normed: Array<DoubleArray>, numClusters: Int, threshold: Float): IntArray {
    val n = normed.size
    val merges = completeLinkage(normed)
    return if (numClusters > 0) {
      cutK(merges, n, numClusters)
    } else {
      cutThreshold(merges, n, threshold.toDouble())
    }
  }

  fun clusterPartial(
    embeddings: Array<FloatArray>,
    sampleCounts: IntArray,
    minSamples: Int,
    numClusters: Int,
    threshold: Float
  ): IntArray {
    val n = embeddings.size
    if (n == 0) return IntArray(0)
    val keep = (0 until n).filter { sampleCounts[it] >= minSamples }
    if (keep.size == n || keep.size <= maxOf(2, numClusters)) {
      return cluster(embeddings, numClusters, threshold)
    }
    val normed = normalizeRows(embeddings)
    val kept = Array(keep.size) { normed[keep[it]] }
    val keptLabels = clusterNormalized(kept, numClusters, threshold)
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
    for (i in 0 until n) {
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

  private fun completeLinkage(normed: Array<DoubleArray>): List<Merge> {
    val n = normed.size
    // Cluster distance matrix indexed by active position.
    val dist = Array(n) { i ->
      DoubleArray(n) { j ->
        if (i == j) {
          Double.POSITIVE_INFINITY
        } else {
          var dot = 0.0
          for (d in normed[i].indices) dot += normed[i][d] * normed[j][d]
          maxOf(0.0, 1.0 - dot)
        }
      }
    }
    val rep = (0 until n).toMutableList()
    val active = (0 until n).toMutableList()
    val merges = mutableListOf<Merge>()
    while (active.size > 1) {
      var bp = 0
      var bq = 1
      var best = Double.POSITIVE_INFINITY
      for (p in active.indices) {
        for (q in p + 1 until active.size) {
          val d = dist[active[p]][active[q]]
          if (d < best) {
            best = d
            bp = p
            bq = q
          }
        }
      }
      val ap = active[bp]
      val aq = active[bq]
      merges.add(Merge(rep[ap], rep[aq], best))
      // Merge aq into ap (complete linkage: max of distances).
      for (k in active) {
        if (k == ap) continue
        val d = maxOf(dist[ap][k], dist[aq][k])
        dist[ap][k] = d
        dist[k][ap] = d
      }
      active.removeAt(bq)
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
