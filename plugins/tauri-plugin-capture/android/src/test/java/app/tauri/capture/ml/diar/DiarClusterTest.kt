package app.tauri.capture.ml.diar

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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
