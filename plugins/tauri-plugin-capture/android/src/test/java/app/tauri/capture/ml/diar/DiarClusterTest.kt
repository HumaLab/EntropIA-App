package app.tauri.capture.ml.diar

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

/**
 * T3 S4/S8: [DiarCluster] must reproduce sherpa-onnx `FastClustering`
 * (row L2 normalization, condensed cosine-distance clamped at 0,
 * complete-linkage agglomerative merges, cutree by distance threshold
 * or by cluster count). Expected labels below were verified against
 * the real fastcluster complete-linkage implementation
 * (`fastcluster.linkage(..., method='complete')` + `cut_tree`).
 */
class DiarClusterTest {

  private fun norm(v: FloatArray): FloatArray {
    var s = 0.0
    for (x in v) s += (x * x).toDouble()
    val n = sqrt(s).toFloat()
    return FloatArray(v.size) { v[it] / n }
  }

  @Test
  fun `threshold cut merges only the close pair`() {
    val a = norm(floatArrayOf(1f, 0f))
    val b = norm(floatArrayOf(0.995f, 0.0999f))
    val c = norm(floatArrayOf(0f, 1f))
    // d(a,b)~0.005, d(a,c)=1.0, d(b,c)~0.9; complete linkage merges a+b first.
    assertArrayEquals(intArrayOf(0, 0, 1), DiarCluster.cluster(arrayOf(a, b, c), -1, 0.65f))
    assertArrayEquals(intArrayOf(0, 0, 0), DiarCluster.cluster(arrayOf(a, b, c), -1, 1.5f))
    assertArrayEquals(intArrayOf(0, 1, 2), DiarCluster.cluster(arrayOf(a, b, c), -1, 0.0f))
  }

  @Test
  fun `known cluster count cuts the tallest merge`() {
    val a = norm(floatArrayOf(1f, 0f))
    val b = norm(floatArrayOf(0.99f, 0.141f))
    val c = norm(floatArrayOf(0f, 1f))
    val d = norm(floatArrayOf(0.141f, 0.99f))
    // Two tight pairs (d~0.01), cross distance ~0.72+.
    assertArrayEquals(intArrayOf(0, 0, 1, 1), DiarCluster.cluster(arrayOf(a, b, c, d), 2, 0.65f))
    assertArrayEquals(intArrayOf(0, 1, 2, 3), DiarCluster.cluster(arrayOf(a, b, c, d), 4, 0.65f))
    assertArrayEquals(intArrayOf(0, 0, 0, 0), DiarCluster.cluster(arrayOf(a, b, c, d), 1, 0.65f))
  }

  @Test
  fun `degenerate inputs match sherpa`() {
    // num_rows == 1 -> [0]; num_rows <= 0 -> [].
    assertArrayEquals(intArrayOf(0), DiarCluster.cluster(arrayOf(floatArrayOf(1f, 0f)), -1, 0.65f))
    assertArrayEquals(intArrayOf(), DiarCluster.cluster(arrayOf(), -1, 0.65f))
  }

  @Test
  fun `short embeddings are assigned to the closest centroid`() {
    // As in pyannote/sherpa ClusterEmbeddings: only embeddings with
    // enough clean speech are clustered; the rest join the closest
    // cluster centroid (cosine similarity).
    val a = norm(floatArrayOf(1f, 0f))
    val a2 = norm(floatArrayOf(0.99f, 0.141f))
    val b = norm(floatArrayOf(0f, 1f))
    val b2 = norm(floatArrayOf(0.141f, 0.99f))
    val short = norm(floatArrayOf(0.995f, 0.0999f)) // near cluster a
    val got = DiarCluster.clusterPartial(
      embeddings = arrayOf(a, a2, b, b2, short),
      sampleCounts = intArrayOf(40000, 40000, 40000, 40000, 1000),
      minSamples = 32000,
      numClusters = -1,
      threshold = 0.65f
    )
    assertArrayEquals(intArrayOf(0, 0, 1, 1, 0), got)
  }

  @Test
  fun `condensed linkage matches the pre-fix square goldens`() {
    // Goldens dumped from the old square-double scan (seed 1234, one matrix per n).
    val goldens = listOf(Triple(9, 0.2f, "0,1,2,3,4,5,6,7,8"), Triple(9, 0.65f, "0,1,2,3,4,0,4,0,2"),
      Triple(40, 0.2f, "0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17,18,19,20,21,22,23,24,25,26,27,28,9,29,30,31,32,33,34,35,27,36,37"),
      Triple(40, 0.65f, "0,1,2,3,0,4,5,6,7,8,3,9,10,11,12,11,13,4,14,5,9,14,7,5,4,15,12,11,16,8,7,15,16,14,1,8,10,11,17,12"),
      Triple(120, 0.2f, "0,1,2,3,4,5,4,6,7,8,9,10,11,12,13,14,15,16,17,18,19,20,21,22,23,24,25,26,27,28,19,29,30,31,19,20,32,33,34,35,36,37,38,39,40,41,42,43,1,44,45,46,47,48,49,38,50,14,41,51,52,53,54,55,56,40,57,58,12,59,60,61,62,39,23,63,64,22,13,65,66,67,68,69,70,71,72,73,74,75,76,77,78,79,80,81,82,83,36,52,78,48,84,85,86,87,88,89,56,90,91,4,92,70,93,7,54,94,95,53"),
      Triple(120, 0.65f, "0,1,2,3,4,5,4,6,7,8,9,10,11,12,13,14,15,13,16,17,8,18,18,19,20,5,6,18,21,22,8,5,12,23,8,18,19,6,24,25,16,8,7,23,26,2,27,3,1,23,17,1,0,24,28,7,19,14,2,24,24,29,17,22,3,26,15,11,12,14,3,19,17,23,20,30,28,19,13,20,21,22,20,25,31,16,32,30,30,33,34,2,2,13,18,27,21,25,16,24,2,24,26,10,34,11,34,0,3,33,30,4,32,31,4,7,17,0,11,29"))
    val rnd = java.util.Random(1234); for (c in goldens.chunked(2)) { val m = Array(c[0].first) { FloatArray(8) { rnd.nextGaussian().toFloat() } }; for ((_, t, w) in c) assertEquals(w, DiarCluster.cluster(m, -1, t).joinToString(",")) }
  }
  @Test
  fun `twelve thousand rows cluster in blocks with bounded memory`() {
    val rnd = java.util.Random(7); val c = Array(3) { FloatArray(16) { rnd.nextGaussian().toFloat() } }
    val n = 12000
    val m = Array(n) { i -> FloatArray(16) { d -> c[i % 3][d] + rnd.nextGaussian().toFloat() * 0.05f } }
    var calls = 0
    val got = DiarCluster.cluster(m, -1, 0.65f, null, { _, _ -> calls++ })
    assertTrue("block path not taken", DiarCluster.lastWasBlocked)
    assertTrue("peak bound", DiarCluster.MAX_DIRECT.toLong() * (DiarCluster.MAX_DIRECT - 1) / 2 * 4 <= 67108864L)
    assertTrue("no progress", calls > 0)
    val per = (0..2).map { s -> (s until n step 3).map { got[it] }.toSet() }
    assertTrue("speakers", per.all { it.size == 1 } && per.flatten().toSet().size == 3)
  }
  @Test
  fun `cancellation aborts clustering`() {
    val rnd = java.util.Random(9); val m = Array(600) { FloatArray(8) { rnd.nextGaussian().toFloat() } }
    val stopped = try { DiarCluster.cluster(m, -1, 0.65f, { true }, null); false } catch (e: DiarCluster.Cancelled) { true }
    assertTrue("cancel ignored", stopped)
  }

  @Test
  fun `all embeddings clustered directly when too few are reliable`() {
    // num_keep(1) <= max(2, num_clusters): cluster everything directly.
    val a = norm(floatArrayOf(1f, 0f))
    val b = norm(floatArrayOf(0f, 1f))
    val got = DiarCluster.clusterPartial(
      embeddings = arrayOf(a, b),
      sampleCounts = intArrayOf(40000, 100),
      minSamples = 32000,
      numClusters = 2,
      threshold = 0.65f
    )
    assertEquals(2, got.toSet().size)
  }
}
