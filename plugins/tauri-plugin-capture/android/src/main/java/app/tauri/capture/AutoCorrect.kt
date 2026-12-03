package app.tauri.capture

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Automatic capture correction (R9 S9): perspective + crop, deskew and
 * margin trim, computed AFTER capture in a background job.
 *
 * Pure Kotlin on `IntArray` (ARGB, row-major) so it stays JVM-testable
 * with synthetic images; the Bitmap/EXIF decode lives in `CapturePlugin`
 * (same downscale + baked orientation as `ImageEdit`). The plugin calls
 * [correct] off the main thread and the TS side applies the returned
 * params through the SAME path as the editor autosave (`edit_photo`
 * from the ORIGINAL + `addEdited`/`registerFile` + `setEditState`), so
 * the editor opens with those params and «Restablecer» undoes them.
 *
 * Never rotates 90°/180° and never applies filters: only a quad (when
 * the page is found with HIGH confidence), a small straightening angle
 * and a margin crop. Anything uncertain yields no correction (the
 * original stays, the UI shows nothing).
 *
 * Thresholds (why these values):
 * - [QUAD_MIN_CONFIDENCE] = 0.60, double the suggestion floor (0.30):
 *   only a page with strong 4-sided edge support auto-applies; anything
 *   weaker keeps the original and the user fixes it by hand.
 * - Area 20-90 %: rejects tiny false quads and near-full-frame shots
 *   (with [IDENTITY_MARGIN] = 3 % there is nothing to correct).
 * - [DESKEW_MIN_PEAK_RATIO] = 1.25 peak/median: clean text pages exceed
 *   it by orders of magnitude (rows collapse into a few bins); uniform
 *   noise stays near 1.0-1.1, so only a sharp peak fires.
 * - |angle| >= 0.5°: below one sweep step a correction is noise.
 * - [TRIM_MAX_FRACTION] = 8 % per side, only while the band is clearly
 *   darker (2x the paper dark-rate) or noisier than the paper (luma gap
 *   >= 25/255): shadows and paper tone never trim, a dark table does.
 */
object AutoCorrect {
  /** High gate for auto-apply (the suggestion floor is 0.30). */
  const val QUAD_MIN_CONFIDENCE = 0.60

  /** Accepted quad area as a fraction of the image. */
  const val QUAD_MIN_AREA = 0.20
  const val QUAD_MAX_AREA = 0.90

  /** Near-identity full frame: every corner within 3 % of its frame corner. */
  const val IDENTITY_MARGIN = 0.03

  /** Deskew sweep range, step and sharpness gate (projection profiles). */
  const val DESKEW_MAX_DEGREES = 15.0
  const val DESKEW_STEP_DEGREES = 0.5
  const val DESKEW_MIN_PEAK_RATIO = 1.25
  const val DESKEW_MIN_DEGREES = 0.5
  /**
   * T22 S5: fine second-stage deskew (see [estimateSkewFine]): narrow
   * ±5° range (the page/frame is already roughly rectified or upright),
   * 0.25° steps, lower peak gate 1.10 with consensus vetoes (wide-range
   * prominence plus 4x4 block agreement, same machinery as the wide
   * stage). Only fills abstains of the coarse stage; a fired coarse
   * angle is never second-guessed.
   */
  const val DESKEW_FINE_MAX_DEGREES = 5.0
  const val DESKEW_FINE_STEP_DEGREES = 0.25
  const val DESKEW_FINE_MIN_PEAK_RATIO = 1.10
  const val DESKEW_FINE_MIN_HALF_RATIO = 1.06
  const val DESKEW_FINE_MAX_HALF_SPLIT = 0.75
  /**
   * T22 S6: prominence exclusion half-width (degrees). Skirt sidelobes
   * of a sharp peak stay inside; a genuinely different tilt lies
   * outside and must pass the prominence gate.
   */
  const val DESKEW_PROMINENCE_EXCLUDE = 2.5
  /** Provenance for [Result.straightenMethod]: no correction applied. */
  const val STRAIGHTEN_METHOD_NONE = "none"
  /** Provenance: the classic ±15°/0.5° projection sweep produced the angle. */
  const val STRAIGHTEN_METHOD_PROJECTION = "projection"
  /** Provenance: the T22 fine ±5°/0.25° gated sweep produced the angle. */
  const val STRAIGHTEN_METHOD_PROJECTION_FINE = "projection-fine"
  /**
   * T22 S5: provenance for the wide ±30°/0.5° sweep (full-frame path
   * only, where hand-held rolls exceed the coarse range). Same 1.25 gate
   * as the coarse stage plus the prominence and block-consensus vetoes.
   */
  const val STRAIGHTEN_METHOD_PROJECTION_WIDE = "projection-wide"
  /**
   * T22 S5-S6: minimum quad/mask coverage (fraction of the frame) for a
   * fine or masked straighten. A partial quad (text-block lock, single
   * page of a spread) measures one page side, not the page the GT spans;
   * derotating the whole output by it harms the GT mean. Below this the
   * measurement abstains (S6: ambiguity keeps the original) and the
   * frame path falls back to the unmasked frame. Calibrated on the 219
   * user-annotated photos (T22): partial quads sit at 0.2-0.5, whole
   * pages at 0.7+.
   */
  const val STRAIGHTEN_MASK_MIN_COVERAGE = 0.55

  /**
   * T22 S6: a quad plausibly covers the whole page (vs a text-block
   * lock or a single spread page) when it spans this share of the
   * frame. Partial quads would measure one page side and derotate the
   * whole output by it, so the fine straighten abstains on them.
   */
  internal fun isPagePlausibleQuad(quad: List<EditMath.NPoint>): Boolean {
    if (quad.size != 4) return false
    if (!quad.all { it.x.isFinite() && it.y.isFinite() }) return false
    return EditMath.quadArea(quad) >= STRAIGHTEN_MASK_MIN_COVERAGE
  }

  /**
   * T22 S5: straighten mask priority. A whole-page DQ quad first
   * (whole-page bias, same region the orientation vote read), else the
   * accepted classic quad when it plausibly covers the page, else null
   * (unmasked frame). Partial quads abstain to the frame. Never throws.
   */
  internal fun pickStraightenMask(
    dqQuad: List<EditMath.NPoint>?,
    classicQuad: List<EditMath.NPoint>?
  ): List<EditMath.NPoint>? {
    // Any geometrically valid DQ guess counts as a mask candidate
    // (translation invariance: the mask only selects WHERE text is
    // read, it never warps); the coverage gate below and the peak,
    // halves and block gates still decide, so a weak guess only widens
    // the reading window instead of forcing a fix. No confidence floor:
    // a low-confidence but well-placed quad still isolates the page.
    try {
      val dqOk = dqQuad?.takeIf { validModelQuad(it) && isPagePlausibleQuad(it) }
      if (dqOk != null) return dqOk
      return classicQuad?.takeIf { isPagePlausibleQuad(it) }
    } catch (_: Exception) {
      return null
    }
  }

  /** Long edge of the warped image the deskew/trim measure on (px). */
  const val MEASURE_LONG_EDGE = 800

  /**
   * T5 S5 (D5, D7): neural orientation gate for the agreement policy.
   * The neural vote applies on its own only when the classic pipeline
   * abstains AND the max-probability reaches this threshold; when both
   * engines pronounce, they must agree (disagreement preserves the
   * original, S6). True-probability regime (raw `fetch_name_0` output
   * already sums to 1.0): 0.90 keeps every correct real-photo vote
   * (min 0.921 on the abstain case) while every wrong synthetic vote on
   * a production-like input stays far below (max 0.462 on GT crops).
   */
  const val ORIENTATION_NEURAL_THRESHOLD = 0.90f

  /**
   * T5c/T9 A S6: full-frame agreement gate. The page path applies any
   * agreeing vote (even weak), but the unwarped frame is weaker
   * evidence (clutter, multiple pages, no isolation), and correlated
   * agreement failures exist (hist_ori o58: classic+neural agree
   * wrongly at 0.51-0.83). The fallback therefore demands
   * [ORIENTATION_NEURAL_THRESHOLD] on the abstain branch (D5) and at
   * least this on the agreement branch. Measured: o58 max wrong
   * agreement 0.834, p33-003 correct agreement 0.888 — 0.85 separates
   * them; p33-002/011/012 correct at >=0.92 still apply.
   */
  const val ORIENTATION_FULL_FRAME_AGREEMENT_THRESHOLD = 0.85f

  /**
   * T21 S5-S6 (L35 pre-registered rule, fixed on AGN 1918 BEFORE
   * looking at AGN 1917 — do not tune on AGN 1917): when the 0.1.10
   * orientation policy abstains (no agreement-based rotation), the
   * PP-LCNet doc-ori vote alone applies if its probability reaches
   * this threshold. The vote is taken on the same input the 0.1.10
   * policy uses for that photo (page warp / DQ crop / full frame per
   * the existing scopes). Provenance records the new decision path
   * as `orientationSource=neural-alone` (distinct from agreement
   * `neural`). Measured: on AGN 1918 the rule fixes 1 miss
   * (page-path hull veto at 0.93) with harm 0; the wrong full-frame
   * vote (90 at 0.82) stays below it.
   */
  const val ORIENTATION_NEURAL_ALONE_THRESHOLD = 0.85f

  /** Provenance source for the T21 neural-alone rule (see above). */
  const val ORIENTATION_SOURCE_NEURAL_ALONE = "neural-alone"

  /**
   * T5/T6 S5-S6 (D5 agreement precedent, D8): P4 "conservative hull"
   * gates for the optional page-corner model
   * (`scripts/ml-bench/corner_policy.py`, pooled over 269 images: P4
   * cuts harmful crops with >3% content loss from 87 to 4 and edge-band
   * loss from 16.3% to 1.1%, at coverage 0.546 -> 0.219).
   *
   * The model quad applies only when the classic quad cleared its
   * production gate ([QUAD_MIN_CONFIDENCE]) AND the model confidence
   * reaches [CORNER_MODEL_THRESHOLD] AND the quad IoU reaches
   * [CORNER_AGREEMENT_IOU]; the applied quad is the hull of both
   * (never smaller than either — S6 prefers excess background over
   * content loss). Anything else, while a corner model is present,
   * abstains: NO quad, exactly the "no correction" result as when
   * classic finds nothing (S6: ambiguity keeps the original).
   *
   * T9 rescue (field report: classic finds nothing, confident DQ thrown
   * away): when classic finds NO quad and the model confidence reaches
   * [CORNER_RESCUE_THRESHOLD], the outset model quad applies alone
   * (source [CORNER_SOURCE_RESCUE], outset [CORNER_RESCUE_OUTSET_PCT])
   * iff it passes [acceptQuad]. The outset errs toward excess background,
   * which S6 prefers over content loss.
   */
  const val CORNER_MODEL_THRESHOLD = 0.50f
  const val CORNER_AGREEMENT_IOU = 0.80
  /**
   * Field50 high-agreement path (P6): when classic and DQ agree at IoU >=
   * 0.90, the hull applies regardless of DQ confidence (no floor: DQ present
   * and geometrically valid is enough). Two independent methods agreeing
   * this closely is strong evidence even when DQ is miscalibrated low
   * (field50: 15 abstains with IoU 0.93-0.96 and DQ < 0.5; 00013 IoU 0.91
   * DQ 0.13). The hull is outer (excess background, S6-safe). Otherwise
   * current P4 (IoU >= 0.80 and DQ >= 0.5). Provenance stays
   * "classic+model-hull" with IoU and confidence recorded, so the HI path
   * is distinguishable (conf < 0.5, IoU >= 0.90). Answers "why 80%, why not
   * 70/60": 0.80/0.5 were tested (0.80/0.85/0.90, DQ 0.3/0.5/0.7) and chosen
   * to minimize harmful crops; lowering IoU to 0.70 would rescue 00001
   * (IoU 0.788) but also many spreads (nocrop IoUs 0.7-0.8). The HI path
   * rescues only very-high-agreement low-conf cases safely.
   */
  const val CORNER_AGREEMENT_IOU_HI = 0.90
  /** Provenance source recorded when the hull of both quads applies. */
  const val CORNER_SOURCE_HULL = "classic+model-hull"
  /**
   * T9 rescue gate: DocQuad-alone confidence. 0.80 excludes the one
   * harmful 4-set rescue (hist_real h30, DQ 0.747) that lower gates add,
   * while keeping every clean hist_syn rescue (min 0.819 at k=1%).
   * Field confident DQs (0.73-0.86) mostly clear it; 0.73-0.79 still
   * abstain (S6: ambiguity keeps the original).
   */
  const val CORNER_RESCUE_THRESHOLD = 0.80
  /**
   * T9 safety outset (percent of the page diagonal) expanded outward
   * from the centroid and clamped to the frame. 1% zeroes the hist_syn
   * s42_v2 loss (0.038 -> 0.007) while keeping IoU >= 0.90; 2% pushes
   * good quads below 0.90 with excess background.
   */
  const val CORNER_RESCUE_OUTSET_PCT = 1.0
  /**
   * D6 step 4: default safety outset for the hull/agreement quad
   * (percent of the page diagonal, same helper as the rescue outset,
   * clamped to the frame). The tight hull regressed spreads (open books
   * lock both detectors on the text block, cutting page margins): a
   * uniform-outset sweep (0/0.5/1/1.5/2/2.3/2.4/2.5/2.6/3% per preset,
   * Python mirror + Kotlin-harness verification) shows 2.4% is the
   * smallest outset with every type's harm>3% AND harm>1% at or below
   * the previous-production (pre-tight) profile on the 321-image pool
   * for presets L1-L3 (2.3% still leaves spread harm>1% at 11 vs 8
   * allowed). L1-L3 keep this default; L4/L5 deliberately tighten it
   * (see PRESETS): the slider also regulates the margin, so Decidido
   * crops tighter to the paper at an explicit book-margin cost.
   * A directional paper-edge signal was prototyped and rejected: local
   * margin misses need local (corner) expansion, but rotated locks point
   * the corner/edge rays into dark background, so ray marching cannot
   * reach the true page corners (see scratch sweep_paper/prof_sector).
   */
  const val CORNER_HULL_OUTSET_PCT = 2.4
  /**
   * Slider outset for L4 «Amplio»: tighter to the paper than the
   * default. Mirror sweep (validated 0.9998 vs harness): on 321,
   * single 29/47 ok90/85 h3 2 h1 2, spread 21/23 h3 4 h1 11 (pre-tight
   * allows 2/8: spread exceeds by +2 h3, +3 h1); the L3->L4 step adds
   * +47 correct at that spread cost. L4 may exceed previous-production
   * harm: that is the user's explicit choice for the decided end.
   */
  const val CORNER_HULL_OUTSET_L4_PCT = 1.5
  /**
   * Slider outset for L5 «Decidido»: closest to the paper (~0.5%).
   * Mirror sweep: on 321, single 47/53 h3 2 h1 7 (at the pre-tight
   * bound 2/7), spread 21/22 h3 10 h1 15 (pre-tight 2/8: +8 h3, +7 h1);
   * on 383, single h3 3/h1 10 vs tight-PROD 2/3 (+1/+7), spread h3 14/h1
   * 19 vs 6/11 (+8/+8). The L4->L5 step adds +33 correct on 321 at that
   * book-margin cost. L5 may exceed previous-production harm: that is
   * the user's explicit choice for the decided end.
   */
  const val CORNER_HULL_OUTSET_L5_PCT = 0.5
  /** Provenance source recorded when the outset model quad applies alone. */
  const val CORNER_SOURCE_RESCUE = "model-rescue"
  /**
   * T13b S5-S6: containment-rescue model gate (C1). The rule fires when
   * the classic quad cleared its production gate but disagrees with the
   * model quad, the classic sits inside the model quad (the text-lock
   * signature) and the model confidence reaches this threshold. 0.70 is
   * the measured gate: over field50 + capturas + agn1912 (162 images) it
   * is the only candidate that passes the harm rule at every level L1-L5
   * on every set while adding spread crops (C2 vetoes too much, C3/C4b
   * add harm, C4 never fires). One measured fire (field50 00004,
   * foto_00004 = agn1912 a2bed533, DQ 0.76): correct at L4/L5, harmless
   * applied below, zero harm regression anywhere.
   */
  const val CORNER_CONTAINMENT_DQ_MIN = 0.70
  /**
   * T13b S5-S6: containment coverage floor — inter(classic, model) /
   * area(classic). The classic must sit (almost) fully inside the model
   * quad; partial overlaps stay ambiguous and abstain (S6).
   */
  const val CORNER_CONTAINMENT_COVERAGE = 0.95
  /**
   * T13b S5-S6: containment size rail — area(classic) / area(model).
   * The classic must be notably smaller (a text block inside the page);
   * same-size disagreements are ambiguity, not containment.
   */
  const val CORNER_CONTAINMENT_RATIO = 0.85
  /** Provenance source recorded when the containment DQ quad applies. */
  const val CORNER_SOURCE_CONTAINMENT = "model-containment"

  /**
   * T12 A S5-S6: provenance sources for the additive best-candidate
   * quad ([Result.candidateQuad], proposed on policy abstain for the
   * editor button only — the background job never applies it). The
   * hull of both quads is preferred (outer bound, S6-safe), else the
   * classic quad, else a confident DocQuad guess alone.
   */
  const val CANDIDATE_SOURCE_HULL = "agreement-hull"
  const val CANDIDATE_SOURCE_CLASSIC = "classic"
  const val CANDIDATE_SOURCE_MODEL = "model"

  /**
   * T19 S5-S8: preset-table identities for provenance
   * (`edit_state.processing.corners.table`). The legacy table keeps
   * the 0.1.4-0.1.8 gates calibrated for the `a72a7cf` weights; the v3
   * table carries the recalibrated gates on v3's confidence scale
   * (measured on the 169-photo user GT, see
   * `/tmp/entropia-ml/user_gt/recalibration.md`); the v4 table carries
   * the T24 recalibrated gates on v4's confidence scale (rescue 0.62,
   * rescue outset 2.0 %, L2-L5; measured on the 219-photo user GT +
   * the 30-photo AGN 1919 final set, see `/tmp/entropia-ml/t24`); the
   * v4-user table carries the T27 user-decided gates for the same v4
   * weights (L49 verbatim), measured on the 249-photo user GT, see
   * `/tmp/entropia-ml/t27/results.md`.
   */
  const val CROP_TABLE_LEGACY_ID = "legacy-v1"
  const val CROP_TABLE_V3_ID = "v3-v1"
  const val CROP_TABLE_V4_ID = "v4-v1"
  /**
   * T27 S5-S8: provenance identity of the user-decided v4 table
   * ([CropPolicy.PRESETS_V4_USER]). Recorded in
   * `edit_state.processing.corners.table` whenever the active corner
   * model is the v4 revision, so a later reader knows the stored crop
   * came from the user table, not the shipped T24 calibration.
   */
  const val CROP_TABLE_V4_USER_ID = "v4-user-v1"

  /**
   * T19 S5-S8: corner model version selecting the recalibrated table.
   * Mirrors `ModelCatalog` (`docquadnet-256` v3 revision `3af429a`);
   * pinned in `ml-constants-sync.test.ts`. Unknown or absent versions
   * fall back to the legacy table (highest gates = most prudent,
   * S6-safe) until they are calibrated with their own table. Kept so
   * existing v3 installs keep selecting the v3 table (see T25).
   */
  const val CORNER_MODEL_V3_VERSION = "3af429a"

  /**
   * T25 S4/S5/S6/S8: corner model version selecting the v4 table.
   * Mirrors `ModelCatalog` (`docquadnet-256` v4 revision `cb76c2f`,
   * user-adopted in L44 accepting the 1.3-1.9 % margin cost);
   * pinned in `ml-constants-sync.test.ts`.
   */
  const val CORNER_MODEL_V4_VERSION = "cb76c2f"

  /**
   * T25 S5-S8: preset-table identity for [modelVersion] (parallels
   * `CropPolicy.presetsFor`): [CROP_TABLE_V4_USER_ID] for the v4
   * revision (which now serves the T27 user table), [CROP_TABLE_V3_ID]
   * for the calibrated v3 revision, [CROP_TABLE_LEGACY_ID] for
   * anything else. The shipped T24 calibration keeps [CROP_TABLE_V4_ID]
   * for the measurement comparison (the probe references [PRESETS_V4]
   * directly). Recorded in `edit_state.processing.corners.table`, so
   * a later reader knows which calibration produced the stored crop.
   * Never throws.
   */
  fun tableIdFor(modelVersion: String?): String =
    when (modelVersion) {
      CORNER_MODEL_V4_VERSION -> CROP_TABLE_V4_USER_ID
      CORNER_MODEL_V3_VERSION -> CROP_TABLE_V3_ID
      else -> CROP_TABLE_LEGACY_ID
    }

  /**
   * D6 step 3: the 5-position «Recorte automático» slider as data. The
   * five gates of the corner agreement policy travel together; the
   * defaults ARE the measured current gates (preset 3, the recommended
   * middle), so existing callers without a policy behave identically.
   * A null [highAgreementIou] switches the P6 high-agreement path off
   * (L1 «Prudente»: P4 only); a null [rescueThreshold] switches the
   * rescue off. A null [containmentThreshold] switches the T13b
   * containment-rescue off. [fromLevel] clamps 1..5 (anything else is
   * classic-side input and must never crash the policy). [hullOutsetPct]
   * is the D6 step 4 safety outset applied to the hull/agreement quad
   * (percent of the page diagonal, same helper as the rescue outset).
   *
   * T19: the table is keyed by the ACTIVE corner model version
   * ([presetsFor]/[fromLevel] with a version): legacy weights keep the
   * legacy table byte-identical, v3 weights select [PRESETS_V3], so a
   * model update never mis-calibrates the control again.
   */
  data class CropPolicy(
    val agreementIou: Double = CORNER_AGREEMENT_IOU,
    val modelMinConf: Double = CORNER_MODEL_THRESHOLD.toDouble(),
    val highAgreementIou: Double? = CORNER_AGREEMENT_IOU_HI,
    val rescueThreshold: Double? = CORNER_RESCUE_THRESHOLD,
    val rescueOutsetPct: Double = CORNER_RESCUE_OUTSET_PCT,
    val hullOutsetPct: Double = CORNER_HULL_OUTSET_PCT,
    val containmentThreshold: Double? = CORNER_CONTAINMENT_DQ_MIN
  ) {
    companion object {
      /** Slider middle: the recommended default (preset 3). */
      const val DEFAULT_LEVEL = 3

      /**
       * Measured presets (field50 + pooled type-balanced sweep, rescue
       * outset k = 1%): L1-L3 keep the 2.4% hull outset (every type at
       * or below the previous-production harm profile; L3 is the
       * recommended middle and the harness-measured default). L4/L5
       * tighten only the outset (gates keep loosening monotonically):
       * L4 1.5%, L5 0.5%. Each slider step is a meaningful tradeoff:
       * correct rises every step while the decided end pays an explicit
       * book-margin cost (mirror sweep, validated 0.9998 vs harness;
       * per-type tables in results_v2.md «slider outset»: L4 spread
       * 4/11 h3/h1 vs pre-tight 2/8 on 321; L5 spread 10/15 vs 2/8 on
       * 321 and 14/19 vs tight-PROD 6/11 on 383). L4/L5 may exceed
       * previous-production harm: that is the user's explicit choice
       * for the decided end. L5 keeps rescue 0.75 (not 0.70): 0.70
       * admits a second marble-bulletin rescue at DQ 0.725 (IMG_2699
       * loss 0.504) that 0.75 abstains on, for one fewer correct crop;
       * 0.75 matches tight-PROD harm on every type on the 383-image
       * pool while 0.70 exceeds it on singles.
       */
      val PRESETS: List<CropPolicy> = listOf(
        CropPolicy(0.80, 0.50, null, null, 1.0, 2.4),
        CropPolicy(0.80, 0.50, 0.93, 0.80, 1.0, 2.4),
        CropPolicy(),
        CropPolicy(0.80, 0.50, 0.88, 0.80, 1.0, CORNER_HULL_OUTSET_L4_PCT),
        CropPolicy(0.80, 0.50, 0.88, 0.75, 1.0, CORNER_HULL_OUTSET_L5_PCT)
      )

      /**
       * T19 S5-S8: recalibrated presets for DocQuadNet v3
       * ([CORNER_MODEL_V3_VERSION]) on v3's confidence scale. Hull
       * margins stay exactly the legacy ones (2.4/2.4/2.4/1.5/0.5 %:
       * the slider still regulates the margin); the confidence gates
       * move down to where v3's mass sits: model floor 0.50 -> 0.40,
       * rescue 0.80/0.75 -> 0.45, containment 0.70 -> 0.45, rescue
       * outset 1.0 -> 1.25 % (the extra outset absorbs the 1-1.5 %
       * fore-edge slivers the k=1 % rescue cut on curved book pages).
       * Gates 0.30-0.60 score identically on the 169 photos: below the
       * 0.60 [QUAD_MIN_CONFIDENCE] accept floor no rescue quad passes
       * anyway, so 0.45 sits mid-flat-region (robust to mirror-vs-device
       * numeric wobble) and fires whenever the quad is geometrically
       * acceptable.
       * Measured on the 169-photo user GT (127 held-out for v3 + 42
       * genuine held-out AGN 1917): every level keeps every user type
       * at or below the legacy+legacy harm (h3 and h1) while L5 on
       * classic-missing photos goes from 0/26 applied (0.1.8) to 6/26
       * applied, 5 correct. See
       * `/tmp/entropia-ml/user_gt/recalibration.md`.
       */
      val PRESETS_V3: List<CropPolicy> = listOf(
        CropPolicy(0.80, 0.40, null, null, 1.25, 2.4, null),
        CropPolicy(0.80, 0.40, 0.93, 0.45, 1.25, 2.4, 0.45),
        CropPolicy(0.80, 0.40, 0.90, 0.45, 1.25, 2.4, 0.45),
        CropPolicy(0.80, 0.40, 0.88, 0.45, 1.25, CORNER_HULL_OUTSET_L4_PCT, 0.45),
        CropPolicy(0.80, 0.40, 0.88, 0.45, 1.25, CORNER_HULL_OUTSET_L5_PCT, 0.45)
      )

      /**
       * T25 S4/S5/S6/S8: recalibrated presets for DocQuadNet v4
       * ([CORNER_MODEL_V4_VERSION]) on v4's confidence scale: the exact
       * T24 evaluated table (same structure as [PRESETS_V3], rescue
       * 0.45 -> 0.62 and rescue outset 1.25 -> 2.0 % for L2-L5; L1
       * byte-identical to the v3 L1). v4's confidence runs higher than
       * v3's (L5 mean 0.58 -> 0.74), so the v3 gates fired
       * confident-but-wrong rescues at 0.60-0.61; the 0.62 gate kills
       * them while keeping every zero-loss rescue (min good 0.633),
       * and the 2.0 % outset absorbs the 1-2 % rescue edge shaves.
       * Held-out 219-photo user GT: zero crops with loss > 3 % at every
       * level and type; fabric wins (AGN 1917 L5 11 -> 29 applied,
       * AGN 1919 final 6 -> 10). Accepted cost (L44): 5 cells with one
       * extra 1.3-1.9 % margin shave, text intact. See
       * `/tmp/entropia-ml/t24/results.md`.
       */
      val PRESETS_V4: List<CropPolicy> = listOf(
        CropPolicy(0.80, 0.40, null, null, 1.25, 2.4, null),
        CropPolicy(0.80, 0.40, 0.93, 0.62, 2.0, 2.4, 0.45),
        CropPolicy(0.80, 0.40, 0.90, 0.62, 2.0, 2.4, 0.45),
        CropPolicy(0.80, 0.40, 0.88, 0.62, 2.0, CORNER_HULL_OUTSET_L4_PCT, 0.45),
        CropPolicy(0.80, 0.40, 0.88, 0.62, 2.0, CORNER_HULL_OUTSET_L5_PCT, 0.45)
      )

      /**
       * T27 S5/S6/S7/S8: user-decided presets for DocQuadNet v4
       * ([CORNER_MODEL_V4_VERSION]). Started from the user's table (L49:
       * `1 = 75% 2,5%; 2 = 65% 2,0%; 3 = 62% 0,5% (posición por defecto);
       * 4 = 59% 0,1%; 5 = 50% -0,5%`), then changed by two later user
       * decisions: L5 margin raised from -0.5 % to 0.0 % («Tu tabla, pero
       * la 5 con margen 0 %»), and the rescue thresholds of L4 raised
       * from 0.59 to 0.61 and of L5 from 0.50 to 0.60 («cambia 59% por
       * 61% y 50% por 60%»). L1-L3 are as first decided. Per level L1..L5 the
       * model-rescue confidence threshold is 0.75 / 0.65 / 0.62 / 0.61
       * / 0.60 (L1 rescue becomes enabled at 0.75; L5 0.60 == the
       * accept floor, so no masking gap), and the margin (outset,
       * percent) is 2.5 / 2.0 / 0.5 / 0.1 / 0.0, applied to BOTH the
       * hull/agreement outset and the rescue outset of that level. A
       * negative margin would inset the crop INTO the page (see
       * [rescueQuadFor]): the quad must stay valid/convex/inside the
       * frame, and the existing outset-only fallback ("only the outset
       * breaks the gate" keeps the unexpanded quad) applies unchanged.
       * Every other v4 gate is untouched: classic min, model floor
       * 0.40, agreement IoU 0.80, HI null/0.93/0.90/0.88/0.88,
       * containment 0.45 (off at L1), accept floor. Measured on the
       * 249-photo user GT (held-out per-fold v4 weights, v4final on
       * AGN 1919) against the shipped [PRESETS_V4]: see
       * `/tmp/entropia-ml/t27/results.md` for the per-level costs the
       * Settings help quotes.
       */
      val PRESETS_V4_USER: List<CropPolicy> = listOf(
        CropPolicy(0.80, 0.40, null, 0.75, 2.5, 2.5, null),
        CropPolicy(0.80, 0.40, 0.93, 0.65, 2.0, 2.0, 0.45),
        CropPolicy(0.80, 0.40, 0.90, 0.62, 0.5, 0.5, 0.45),
        CropPolicy(0.80, 0.40, 0.88, 0.61, 0.1, 0.1, 0.45),
        // L5 rescue 0.60 deliberately equals the accept floor
        // (QUAD_MIN_CONFIDENCE), so no rescue gap is masked.
        CropPolicy(0.80, 0.40, 0.88, 0.60, 0.0, 0.0, 0.45)
      )

      /**
       * T27 S4/S5/S6/S8: table backing inference for [modelVersion]
       * (the version of the spec that actually runs,
       * `ModelStore.activeSpec`): the T27 user table for the v4
       * revision, the v3 table for the calibrated v3 revision, the
       * legacy table for anything else (legacy weights, absent model,
       * unknown revision: highest gates = most prudent, S6-safe).
       * The shipped T24 v4 table ([PRESETS_V4]) stays in the source
       * for the level-by-level measurement comparison. Never throws.
       */
      fun presetsFor(modelVersion: String?): List<CropPolicy> =
        when (modelVersion) {
          CORNER_MODEL_V4_VERSION -> PRESETS_V4_USER
          CORNER_MODEL_V3_VERSION -> PRESETS_V3
          else -> PRESETS
        }

      /** Level 1..5 to its preset (anything else clamps, never throws). */
      fun fromLevel(level: Int): CropPolicy =
        PRESETS[level.coerceIn(1, 5) - 1]

      /**
       * T19 S5-S8: level 1..5 to its preset in the table backing
       * [modelVersion] (anything else clamps, never throws). A null or
       * unknown version serves the legacy table, so existing callers
       * without a version behave exactly as before.
       */
      fun fromLevel(level: Int, modelVersion: String?): CropPolicy =
        presetsFor(modelVersion)[level.coerceIn(1, 5) - 1]
    }
  }

  /** Quarter-turn corrections the neural/classic orientation may emit. */
  private val VALID_ROTATIONS = setOf(0, 90, 180, 270)

  /**
   * T5c/T9 S5-S6 (D5 agreement, S6 preservation): scope recorded in
   * [Result.orientationScope] when the rotation was decided on the
   * whole unwarped frame (no quad applied). Page-path results leave it
   * null, so the model-less classic path stays byte-identical.
   */
  const val ORIENTATION_SCOPE_FULL_FRAME = "full-frame"

  /**
   * T20 S5-S6: scope recorded in [Result.orientationScope] when the
   * rotation was decided on the DQ-crop warp (the model quad warped at
   * full detail) after no agreement quad applied. The DQ crop
   * isolates the page (less desk clutter) so the vote is page-like;
   * when it abstains the existing full-frame fallback still runs, so
   * previous full-frame behavior is preserved.
   */
  const val ORIENTATION_SCOPE_DQ_CROP = "dq-crop"

  /**
   * T5 S5: neural orientation source, applied on the same upright-warp
   * input `PageOrientation` uses. Returns the correction guess, or null
   * to abstain (model unavailable, file missing, inference error,
   * caller-side below-threshold filtering). Never throws: a throwing
   * model is treated as abstaining, exactly like `orientationModel ==
   * null`.
   */
  fun interface OrientationModel {
    fun predict(argb: IntArray, w: Int, h: Int): OrientationGuess?
  }

  /**
   * T5/T6 S5-S6 (D8): one page-corner model guess. [quad] is the model
   * quad in normalized 0..1 image coordinates (TL, TR, BR, BL, same
   * convention as the classic quads); [confidence] is the model
   * confidence the [CORNER_MODEL_THRESHOLD] gate reads
   * (DocQuad: `minPeakProb * cornerMaskIou`).
   */
  data class CornerGuess(
    val quad: List<EditMath.NPoint>,
    val confidence: Double,
    val modelId: String,
    val modelVersion: String,
    val modelSha256: String
  )

  /**
   * T5/T6 S5-S6: optional page-corner model source, run on the same
   * detection input as the classic pipeline. Returns the model guess,
   * or null to abstain (model file missing, inference error,
   * caller-side below-threshold filtering). Never throws: a throwing
   * model (including [Error]) is treated as abstaining, exactly like a
   * null guess — and a null guess behaves as model absent (classic as
   * today), because a broken model must not change behavior. A
   * low-confidence vote from a present model is ambiguity, not
   * failure, so the caller abstains instead of falling back.
   */
  fun interface CornerModel {
    fun predict(argb: IntArray, w: Int, h: Int): CornerGuess?
  }

  /**
   * T5 S5/S6 (D8): one neural orientation vote. [rotationToApply] uses
   * the same convention as [Result.rotationDegrees] (clockwise
   * correction that makes the page upright); [probability] is the
   * max-class probability the [ORIENTATION_NEURAL_THRESHOLD] gate reads;
   * [probs] are the class probabilities in model label order.
   */
  data class OrientationGuess(
    val rotationToApply: Int,
    val probability: Float,
    val probs: FloatArray,
    val modelId: String,
    val modelVersion: String,
    val modelSha256: String
  )

  /**
   * R9 field diagnosis: one-line summary of an auto-correct decision,
   * logged with tag `EntropiaAutoCorrect` (see `CapturePlugin`). Pure
   * and JVM-tested: `apply` when the result would change the output
   * (quad, non-zero trim, |skew| >= 0.5° or a quarter-turn rotation),
   * else `none`, always with the confidence, the quad presence, the
   * skew, the rotation + orientation confidence/reason and the trim
   * bands (standalone `trim` plus the folded `skinTrim`/`appliedTrim`).
   */
  fun describe(result: Result): String {
    val decision = if (
      result.quad != null || isSignificantTrim(result.trim) ||
        isSignificantTrim(result.appliedTrim) ||
        kotlin.math.abs(result.straightenDegrees) >= DESKEW_MIN_DEGREES ||
        result.rotationDegrees != 0
    ) "apply" else "none"
    val quad = if (result.quad != null) "4pts" else "null"
    val t = result.trim
    val s = result.skinTrim
    val a = result.appliedTrim
    return "decision=$decision confidence=${result.confidence} " +
      "quad=$quad skew=${result.straightenDegrees} " +
      "straightenMethod=${result.straightenMethod} " +
      "rotation=${result.rotationDegrees} " +
      "orientationConfidence=${result.orientationConfidence} " +
      "orientationReason=${result.orientationReason} " +
      "orientationSource=${result.orientationSource} " +
      "orientationScope=${result.orientationScope ?: "-"} " +
      "orientationModelId=${result.orientationModelId ?: "-"} " +
      "orientationProbability=${result.orientationProbability} " +
      "orientationNeuralConsulted=${result.orientationNeuralConsulted} " +
      "orientationNeuralRotation=${result.orientationNeuralRotation} " +
      "orientationNeuralProbability=${result.orientationNeuralProbability} " +
      "cornerSource=${result.cornerSource} " +
      "cornerModelId=${result.cornerModelId ?: "-"} " +
      "cornerModelConfidence=${result.cornerModelConfidence} " +
      "cornerAgreementIoU=${result.cornerAgreementIoU} " +
      "cornerOutsetPct=${result.cornerOutsetPct} " +
      "cornerConsulted=${result.cornerConsulted} " +
      "dewarpAuto=${result.dewarpAuto} " +
      "dewarpModelVersion=${result.dewarpModelVersion ?: "-"} " +
      "aspectDecision=${result.aspectDecision} " +
      "aspectProjective=${result.aspectProjective} " +
      "aspectEdge=${result.aspectEdge} " +
      candidateSummary(result) +
      "trim=left=${t.left},top=${t.top},right=${t.right},bottom=${t.bottom} " +
      "skinTrim=left=${s.left},top=${s.top},right=${s.right},bottom=${s.bottom} " +
      "appliedTrim=left=${a.left},top=${a.top},right=${a.right},bottom=${a.bottom}"
  }

  /** Margin trim cap per side (fraction of the warped image). */
  const val TRIM_MAX_FRACTION = 0.08

  /**
   * R9b: true when the trim removes enough to matter. Sub-percent
   * slivers are measurement noise: they must not mark the page
   * «Corregida automáticamente» nor write an edited file. The gate is
   * on the removed area: 1 - (1-l-r) * (1-t-b) >= 2 %.
   */
  const val TRIM_MIN_SIGNIFICANT_AREA = 0.02

  /** A band trims while its dark-rate is at least this multiple of the paper's. */
  const val TRIM_DARK_RATE_FACTOR = 2.0

  /** ...or while the paper-to-band mean luma gap reaches this (0-255). */
  const val TRIM_MIN_LUMA_GAP = 25.0

  /**
   * R9b: a trim band must average below this luma to count as
   * background. Shadowed paper (~140) is darker than lit paper but is
   * still content: trimming it eats margins and text edges.
   */
  const val TRIM_BG_MAX_LUMA = 120.0

  /**
   * R9b: a trim band carrying text (ink dark fraction in this range) is
   * never trimmed, even when dark overall. Deep-shadowed text would
   * otherwise be cropped away.
   */
  const val TRIM_TEXT_MIN_DARK = 0.02
  const val TRIM_TEXT_MAX_DARK = 0.60

  /** Fixed dark threshold for the trim (table vs paper, not Otsu). */
  const val TRIM_DARK_LUMA = 128

  /** Trim fractions of the measured (warped, or original) image. */  data class CropFractions(
    val left: Double,
    val top: Double,
    val right: Double,
    val bottom: Double
  ) {
    fun isZero(): Boolean =
      left == 0.0 && top == 0.0 && right == 0.0 && bottom == 0.0

    companion object {
      val ZERO = CropFractions(0.0, 0.0, 0.0, 0.0)
    }
  }

  /** Nearest-neighbor perspective warp of a quad into an upright image. */
  data class Warped(val pixels: IntArray, val width: Int, val height: Int)

  /** Long edge of the working decode for the auto-correct job (px). */
  const val REFINE_LONG_EDGE = 1600

  /**
   * Full auto-correct decision: the accepted high-confidence quad (or
   * null), the straightening correction in `edit_photo` degrees (0 when
   * the peak is not sharp or below half a degree), the margin trim in
   * the ORIGINAL frame (zero when a quad was accepted: the trim folds
   * into it via [EditMath.insetQuad]), and the detector confidence.
   *
   * R9d: [rotationDegrees] is the quarter-turn correction that makes
   * the warped page upright (0/90/180/270, the existing
   * `rotationDegrees` edit param, 0 when the orientation gate fails),
   * [orientationConfidence] is |ascender score| with
   * [orientationReason] naming the gate (`upright`, `upside-down`,
   * `sideways-ccw`, `sideways-cw`, `low-family-ratio=…`,
   * `low-ascender=…`, `few-lines=…`, `low-ink=…`). [skinTrim] is the
   * warped-frame skin trim folded into the quad and [appliedTrim] is
   * the total folded trim (dark + skin) for the decision log; both
   * stay ZERO when no quad was accepted.
   */
  data class Result(
    val quad: List<EditMath.NPoint>?,
    val straightenDegrees: Double,
    val trim: CropFractions,
    val confidence: Double,
    val rotationDegrees: Int = 0,
    val orientationConfidence: Double = 0.0,
    val orientationReason: String = "none",
    val skinTrim: CropFractions = CropFractions.ZERO,
    val appliedTrim: CropFractions = CropFractions.ZERO,
    /** T5 S6 (D8) provenance: which engine decided the orientation. */
    val orientationSource: String = "none",
    val orientationModelId: String? = null,
    val orientationModelVersion: String? = null,
    val orientationModelSha256: String? = null,
    /** Max-class probability when neural, classic |ascender score| when classic, 0 when none. */
    val orientationProbability: Double = 0.0,
    /**
     * T8 S6 (D8): true when the neural model was consulted for this
     * decision (model present and a warp to vote on), whatever the
     * outcome; [orientationNeuralRotation]/[orientationNeuralProbability]
     * are its raw vote (null when inference failed — the classifier
     * itself never gates: it runs fully open and the agreement policy
     * below owns the single threshold, so a low vote still counts as
     * disagreement). Stay false/null without a model, so the model-less
     * path is unchanged.
     */
    val orientationNeuralConsulted: Boolean = false,
    val orientationNeuralRotation: Int? = null,
    val orientationNeuralProbability: Double? = null,
    /**
     * T5/T6 S5-S6 (D8) provenance: which engine decided the corners.
     * [CORNER_SOURCE_HULL] when the hull of the classic and model
     * quads applied, [CORNER_SOURCE_RESCUE] when the outset model quad
     * applied alone, else "none" (classic-only, disagreement abstain,
     * or no quad at all).
     */
    val cornerSource: String = "none",
    val cornerModelId: String? = null,
    val cornerModelVersion: String? = null,
    val cornerModelSha256: String? = null,
    /** Model confidence when a corner model returned a guess, else 0. */
    val cornerModelConfidence: Double = 0.0,
    /**
     * Quad IoU(classic, model) when both quads were present and the
     * model quad was valid, else null. The [CORNER_AGREEMENT_IOU] gate
     * reads this value. Null on the rescue path (no classic quad).
     */
    val cornerAgreementIoU: Double? = null,
    /**
     * T9 rescue safety outset in percent of the page diagonal (0 when no
     * rescue applied, [CORNER_RESCUE_OUTSET_PCT] when the rescue quad
     * applied). Recorded in provenance and the decision log.
     */
    val cornerOutsetPct: Double = 0.0,
    /**
     * T5/T6 S6 (D8): true when a corner model was present and ran on
     * the detection input, whatever the outcome (applied hull,
     * disagreement abstain, or a failed inference that fell back to
     * classic). Stays false without a model, so the model-less path is
     * unchanged.
     */
    val cornerConsulted: Boolean = false,
    /**
     * T12 A S5-S6: best-candidate quad on policy abstain (additive).
     * The preferred proposal (agreement hull, else classic quad, else
     * confident model quad) with its source and confidence. The editor
     * button («Corregir automáticamente») loads it in Perspectiva mode
     * with a «poca seguridad» notice; the background auto-correct
     * ignores it ([quad] stays null, so no trim/orientation applies
     * either). Null without a corner model, so the classic path stays
     * byte-identical.
     */
    val candidateQuad: List<EditMath.NPoint>? = null,
    val candidateSource: String? = null,
    val candidateConfidence: Double = 0.0,
    /**
     * T5c/T9 S5-S6 (D5, D6, D8): scope of the orientation decision.
     * [ORIENTATION_SCOPE_FULL_FRAME] when the rotation was decided on
     * the whole unwarped frame (no quad applied); null on the page
     * path, so the model-less classic result stays byte-identical.
     */
    val orientationScope: String? = null,
    /**
     * T22 S5-S6 (D8): which deskew stage produced [straightenDegrees].
     * [STRAIGHTEN_METHOD_NONE] (no correction), [STRAIGHTEN_METHOD_PROJECTION]
     * (the classic ±15°/0.5° sweep), [STRAIGHTEN_METHOD_PROJECTION_FINE]
     * (the narrow ±5°/0.25° second stage with the prominence and
     * block-consensus vetoes).
     * The orientation scope (null page, "dq-crop", "full-frame") names
     * the measured input. Recorded in `edit_state.processing` next to
     * the angle, and in the [describe] line. Plain data, never throws.
     */
    val straightenMethod: String = STRAIGHTEN_METHOD_NONE,
    /**
     * T26 S5/S6 (D8): which aspect estimate won the output size
     * ([EditMath.ASPECT_PATH_PROJECTIVE], [EditMath.ASPECT_PATH_EDGE_NULL]
     * or [EditMath.ASPECT_PATH_EDGE_DISAGREEMENT];
     * [EditMath.ASPECT_PATH_NONE] when no quad applied). Recorded in
     * `edit_state.processing.corners.aspect` with the two compared
     * estimates, and in the [describe] line. Plain data, never throws.
     */
    val aspectDecision: String = EditMath.ASPECT_PATH_NONE,
    val aspectProjective: Double? = null,
    val aspectEdge: Double? = null,
    /**
     * T30-B S5/S6: the background worker decided the automatic flatten
     * (frozen A7 variant, reversible `dewarp` edit param like
     * crop/rotation). True only in Advanced mode with the Settings
     * switch on, the grid weights installed and an applied page quad;
     * the provenance below names the weights that will run in
     * `edit_photo` (the actual flatten runs there, shared with the
     * manual path; failures there fall back silently). Recorded in
     * `edit_state.processing.dewarp` with tau/margin.
     */
    val dewarpAuto: Boolean = false,
    val dewarpModelId: String? = null,
    val dewarpModelVersion: String? = null,
    val dewarpModelSha256: String? = null,
    val dewarpTau: Double? = null,
    val dewarpMargin: Double? = null
  )

  /**
   * Computes the correction for one capture. [pixels]/[w]/[h] is the
   * <= 800 px detection decode (the R9b field-calibrated scale).
   * [refPixels]/[refW]/[refH] is the optional ~1600 px decode the edge
   * refinement and the measure warp run on (defaults to the detection
   * image); [focalPx] is the focal length in pixels of that
   * refine/warp image (R9c S9a, EXIF of the original; null keeps the
   * unknown-f aspect path).
   */
  fun correct(
    pixels: IntArray,
    w: Int,
    h: Int,
    focalPx: Double? = null,
    refPixels: IntArray? = null,
    refW: Int = 0,
    refH: Int = 0,
    orientationModel: OrientationModel? = null,
    cornerModel: CornerModel? = null,
    cropPolicy: CropPolicy = CropPolicy()
  ): Result {
    if (w <= 0 || h <= 0 || pixels.size < w * h) {
      return Result(null, 0.0, CropFractions.ZERO, 0.0)
    }
    try {
      // R9b: the paper-region detector runs first (photometry survives
      // cluttered desks where Hough lines drown); CornerDetect stays as
      // the fallback for clean high-contrast scans. R9c: detection runs
      // on the <= 800 px decode (the R9b field-calibrated scale: scores
      // are scale-sensitive and the 0.60 gate was set there), while the
      // edge refinement and the warp measure on the ~1600 px decode
      // ([refPixels]). Normalized quads transfer between the two.
      // [focalPx] is the focal length in pixels of the refine/warp
      // image (R9c S9a; null keeps the unknown-f aspect path).
      val hasRef = refPixels != null && refW > 0 && refH > 0 && refPixels.size >= refW * refH
      val rw = if (hasRef) refW else w
      val rh = if (hasRef) refH else h
      val rp = if (hasRef) refPixels!! else pixels
      val paper = try {
        PaperRegion.detect(pixels, w, h)
      } catch (_: Exception) {
        null
      }
      val paperQuad = paper?.takeIf { acceptQuadAt(it, w, h) }?.quad
      val paperConfidence = paper?.confidence ?: 0.0
      // R9c S9b: tighten the photometric quad with gradient edges
      // before anything measures on it. A refinement that fails its own
      // gates (support gain, 8 % shift) or the high gate leaves the
      // coarse quad in place; a hand over a margin is extrapolated from
      // the clean part of that side, excluding the thumb.
      val tightQuad = if (paperQuad != null) {
        val refined = try {
          EdgeRefine.refine(rp, rw, rh, paperQuad)
        } catch (_: Exception) {
          null
        }
        val gated = refined?.takeIf { acceptQuadAt(CornerDetect.SuggestResult(it, paperConfidence), w, h) }
        // Paper-consistency veto (R9c): a refinement that changes the
        // snapped paper locked onto clutter — keep the coarse quad.
        if (gated != null && !paperConsistent(paperQuad, gated, rw, rh, focalPx)) null else gated
      } else {
        null
      }
      val useQuad = tightQuad ?: paperQuad
      val suggest = if (useQuad != null) {
        paper?.copy(quad = useQuad)
      } else {
        try {
          CornerDetect.suggest(pixels, w, h)
        } catch (_: Exception) {
          null
        }
      }
      val accepted = if (useQuad != null) {
        suggest
      } else {
        suggest?.takeIf { acceptQuadAt(it, w, h) }
      }
      var quad = accepted?.quad
      val confidence = accepted?.confidence ?: 0.0
      // T5/T6 S5-S6 (D5 agreement precedent, D8): P4 conservative-hull
      // corner policy (`scripts/ml-bench/corner_policy.py`). The model
      // runs on the SAME detection input as the classic pipeline above,
      // and the hull applies as-is below (no trim folding: "never
      // smaller than either" holds end to end).
      // T9 rescue: when classic finds NO quad and the model is confident
      // (>= CORNER_RESCUE_THRESHOLD), the outset model quad applies alone
      // (source "model-rescue") iff it passes acceptQuad; else abstain.
      // A null guess, an invalid guess, or a throwing model (any
      // Throwable, including Error) is a model FAILURE and behaves as
      // model absent: the classic decision below runs unchanged (a
      // broken model must not change behavior). A low-confidence vote
      // from a present model is AMBIGUITY, not failure: like any other
      // disagreement it abstains with NO quad — the "no correction"
      // result exactly as when classic finds nothing, so trims and
      // orientation are not applied either (S6: ambiguity keeps the
      // original). Guarded by `cornerModel != null`, so the classic
      // path stays byte-identical. Pinned in AutoCorrectCornerModelTest.
      var cornerSource = "none"
      var cornerModelId: String? = null
      var cornerModelVersion: String? = null
      var cornerModelSha256: String? = null
      var cornerModelConfidence = 0.0
      var cornerAgreementIoU: Double? = null
      var cornerOutsetPct = 0.0
      var cornerConsulted = false
      var candidateQuad: List<EditMath.NPoint>? = null
      var candidateSource: String? = null
      var candidateConfidence = 0.0
      if (cornerModel != null) {
        cornerConsulted = true
        val guess = try {
          cornerModel.predict(pixels, w, h)
        } catch (_: Throwable) {
          // Optional model (missing runtime, OOM, linkage): never
          // breaks the classic correction, falls back as if absent.
          null
        }
        val validGuess = guess?.takeIf { validModelQuad(it.quad) }
        if (validGuess != null) {
          cornerModelId = validGuess.modelId
          cornerModelVersion = validGuess.modelVersion
          cornerModelSha256 = validGuess.modelSha256
          cornerModelConfidence = validGuess.confidence
          val iou = if (quad != null) quadIoU(quad, validGuess.quad) else null
          cornerAgreementIoU = iou
          // T12 A: the abstain proposal (additive): preferred hull,
          // else the classic quad, else a confident model quad. It
          // travels only through the abstain fallbacks below (the
          // applied hull/rescue returns ignore it), so the background
          // correction never applies it.
          bestCandidate(quad, confidence, validGuess, w, h)?.let {
            candidateQuad = it.first
            candidateSource = it.second
            candidateConfidence = it.third
          }
          val agreeHi = quad != null &&
            cropPolicy.highAgreementIou != null &&
            iou != null && iou >= cropPolicy.highAgreementIou
          val agreeStd = quad != null &&
            validGuess.confidence >= cropPolicy.modelMinConf &&
            iou != null && iou >= cropPolicy.agreementIou
          val agree = agreeHi || agreeStd
          if (agree) {
            // D6 step 4: the hull carries the outward safety outset
            // ([hullOutsetPct] % of the page diagonal, same helper as
            // the rescue outset, clamped to the frame) before the
            // geometric gate; otherwise tight text-block locks cut page
            // margins. When only the outset breaks the gate (a page
            // filling most of the frame: the outset clamps to the frame
            // and exceeds the area cap), the unexpanded hull still
            // applies — it is exactly what 0.1.0 applied, and the page
            // is real (two detectors agree). Only a hull that fails the
            // gate on its own abstains (S6), exactly like a fit failure.
            val hull = hullQuadFor(quad!!, validGuess.quad)
            val expanded = if (hull != null) {
              rescueQuadFor(
                hull, w, h, cropPolicy.hullOutsetPct
              )
            } else {
              null
            }
            val fits = expanded != null &&
              acceptQuadAt(CornerDetect.SuggestResult(expanded, confidence), w, h)
            if (fits) {
              quad = expanded
              cornerSource = CORNER_SOURCE_HULL
              cornerOutsetPct = cropPolicy.hullOutsetPct
            } else if (hull != null &&
              acceptQuadAt(CornerDetect.SuggestResult(hull, confidence), w, h)
            ) {
              // Outset-only failure: keep the unexpanded agreement hull
              // with no outset recorded (0.0).
              quad = hull
              cornerSource = CORNER_SOURCE_HULL
              cornerOutsetPct = 0.0
            } else {
              // The fit failed its own gate: abstain on corners, never
              // force — but the full-frame orientation fallback below
              // still runs (T5c/T9 A: rotation-only, same agreement).
              return fullFrameFallback(
                pixels, w, h, 0.0, orientationModel,
                cornerModelId, cornerModelVersion, cornerModelSha256,
                cornerModelConfidence, cornerAgreementIoU, true,
                candidateQuad, candidateSource, candidateConfidence,
              maskQuad = quad
              )
            }
          } else if (quad == null &&
            cropPolicy.rescueThreshold != null &&
            validGuess.confidence >= cropPolicy.rescueThreshold
          ) {
            // T9 rescue: classic absent, confident model. The outset quad
            // applies as-is (no trim folding, like the hull) iff it
            // passes the geometric gate. When only the outset breaks the
            // gate (a page filling most of the frame), the raw clamped
            // model quad still applies with no outset recorded — same
            // fallback contract as the hull path above. Otherwise abstain
            // to the full-frame fallback (S6).
            val rescued = rescueQuadFor(
              validGuess.quad, w, h, cropPolicy.rescueOutsetPct
            )
            val fits = rescued != null &&
              acceptQuadAt(
                CornerDetect.SuggestResult(rescued, validGuess.confidence), w, h
              )
            if (fits) {
              quad = rescued
              cornerSource = CORNER_SOURCE_RESCUE
              cornerOutsetPct = cropPolicy.rescueOutsetPct
            } else if (cropPolicy.rescueOutsetPct != 0.0) {
              val raw = rescueQuadFor(validGuess.quad, w, h, 0.0)
              val rawFits = raw != null &&
                acceptQuadAt(
                  CornerDetect.SuggestResult(raw, validGuess.confidence), w, h
                )
              if (rawFits) {
                quad = raw
                cornerSource = CORNER_SOURCE_RESCUE
                cornerOutsetPct = 0.0
              } else {
                return fullFrameFallback(
                  pixels, w, h, 0.0, orientationModel,
                  cornerModelId, cornerModelVersion, cornerModelSha256,
                  cornerModelConfidence, cornerAgreementIoU, true,
                  candidateQuad, candidateSource, candidateConfidence,
                maskQuad = quad
                )
              }
            } else {
              return fullFrameFallback(
                pixels, w, h, 0.0, orientationModel,
                cornerModelId, cornerModelVersion, cornerModelSha256,
                cornerModelConfidence, cornerAgreementIoU, true,
                candidateQuad, candidateSource, candidateConfidence,
              maskQuad = quad
              )
            }
          } else if (quad != null &&
            cropPolicy.containmentThreshold != null &&
            validGuess.confidence >= cropPolicy.containmentThreshold &&
            containedQuad(quad, validGuess.quad)
          ) {
            // T13b containment-rescue (C1): the classic cleared its gate
            // but disagrees, and sits inside the confident model quad
            // (the text-lock signature). The outset model quad applies
            // alone — same accept-gate + outset-only fallback contract
            // as the hull/rescue paths, no trim folding (S6 prefers the
            // excess background). Anything else abstains (S6).
            val contained = rescueQuadFor(
              validGuess.quad, w, h, cropPolicy.hullOutsetPct
            )
            val fits = contained != null &&
              acceptQuadAt(
                CornerDetect.SuggestResult(contained, validGuess.confidence), w, h
              )
            if (fits) {
              quad = contained
              cornerSource = CORNER_SOURCE_CONTAINMENT
              cornerOutsetPct = cropPolicy.hullOutsetPct
            } else if (cropPolicy.hullOutsetPct != 0.0) {
              val raw = rescueQuadFor(validGuess.quad, w, h, 0.0)
              val rawFits = raw != null &&
                acceptQuadAt(
                  CornerDetect.SuggestResult(raw, validGuess.confidence), w, h
                )
              if (rawFits) {
                quad = raw
                cornerSource = CORNER_SOURCE_CONTAINMENT
                cornerOutsetPct = 0.0
              } else {
                return fullFrameFallback(
                  pixels, w, h, 0.0, orientationModel,
                  cornerModelId, cornerModelVersion, cornerModelSha256,
                  cornerModelConfidence, cornerAgreementIoU, true,
                  candidateQuad, candidateSource, candidateConfidence,
                maskQuad = quad
                )
              }
            } else {
              return fullFrameFallback(
                pixels, w, h, 0.0, orientationModel,
                cornerModelId, cornerModelVersion, cornerModelSha256,
                cornerModelConfidence, cornerAgreementIoU, true,
                candidateQuad, candidateSource, candidateConfidence,
              maskQuad = quad
              )
            }
          } else {
            // Disagreement (or no classic quad to agree with): abstain
            // on corners (S6), but still evaluate the DQ-crop warp
            // first (T20: the model quad isolates the page) and then
            // the full-frame orientation (T5c/T9 A).
            return fullFrameFallback(
              pixels, w, h, 0.0, orientationModel,
              cornerModelId, cornerModelVersion, cornerModelSha256,
              cornerModelConfidence, cornerAgreementIoU, true,
              candidateQuad, candidateSource, candidateConfidence,
              validGuess.quad, validGuess.confidence, cropPolicy,
              rp, rw, rh, focalPx,
              maskQuad = quad
            )
          }
        }
      }
      // R9b S9c: the trim measures the WARPED page and only exists when
      // a quad was accepted. Without a quad there is no warp to measure
      // on, so a standalone trim is never emitted (it was the bogus 8 %
      // symmetric crop of the field report).
      val warped = if (quad != null) warpQuad(rp, rw, rh, quad, focalPx, MEASURE_LONG_EDGE, cornerSource != "none") else null
      if (quad != null && warped == null) {
        // The quad failed to warp: report the quad alone rather than a
        // trim measured on the unwarped frame.
        val aspect = aspectInfoFor(quad, rw, rh, focalPx, cornerSource != "none")
        return Result(
          quad, 0.0, CropFractions.ZERO, confidence,
          cornerSource = cornerSource,
          cornerModelId = cornerModelId,
          cornerModelVersion = cornerModelVersion,
          cornerModelSha256 = cornerModelSha256,
          cornerModelConfidence = cornerModelConfidence,
          cornerAgreementIoU = cornerAgreementIoU,
          cornerOutsetPct = cornerOutsetPct,
          cornerConsulted = cornerConsulted,
          aspectDecision = aspect.path,
          aspectProjective = aspect.projective,
          aspectEdge = aspect.edge
        )
      }
      val mw = warped?.width ?: w
      val mh = warped?.height ?: h
      val mp = warped?.pixels ?: pixels
      if (interrupted()) return Result(
        null, 0.0, CropFractions.ZERO, 0.0,
        cornerSource = "none",
        cornerModelId = cornerModelId,
        cornerModelVersion = cornerModelVersion,
        cornerModelSha256 = cornerModelSha256,
        cornerModelConfidence = cornerModelConfidence,
        cornerAgreementIoU = cornerAgreementIoU,
        cornerConsulted = cornerConsulted
      )
      // R9e S9a/S9e: orientation on a full-detail warp (as the
      // existing rotationDegrees edit param). The measure warp above
      // is capped at 800 px, where bleed and blur erase the ascender
      // stalks; warping the ~1600 px refine decode again at 1600 keeps
      // ~1:1 sampling so the ascender vote sees real stroke detail.
      // Below the family/ascender gates the rotation stays 0 with the
      // reason logged.
      val orientWarped = if (quad != null && hasRef) {
        try {
          warpQuad(rp, rw, rh, quad, focalPx, PageOrientation.ORIENTATION_LONG_EDGE, cornerSource != "none")
        } catch (_: Exception) {
          null
        }
      } else {
        null
      }
      val orientation = if (quad != null && orientWarped != null) {
        try {
          PageOrientation.estimate(orientWarped.pixels, orientWarped.width, orientWarped.height)
        } catch (_: Exception) {
          PageOrientation.Result(0, 0.0, "failed", 1.0, 0.0)
        }
      } else if (quad != null && warped != null) {
        // No refine decode: fall back to the measure warp (the family
        // vote still works at 800 px; only the ascender signal is weak).
        try {
          PageOrientation.estimate(mp, mw, mh)
        } catch (_: Exception) {
          PageOrientation.Result(0, 0.0, "failed", 1.0, 0.0)
        }
      } else {
        PageOrientation.Result(0, 0.0, "no-warp", 1.0, 0.0)
      }
      // T8 S5 (D5, D7): agreement policy. The model predicts on the SAME
      // warp input PageOrientation used above. The neural vote applies
      // only when the classic pipeline agrees with it, or when the
      // classic pipeline abstains and the neural max-probability reaches
      // ORIENTATION_NEURAL_THRESHOLD. A confident disagreement means the
      // input is ambiguous, so the original is preserved (S6) instead of
      // either rotation. Corners/quad logic is untouched (D6).
      // INTENDED (R3-001, S6): the disagreement veto is
      // probability-independent — ANY disagreeing neural vote, even a
      // weak 0.05, against a pronounced classic rotation yields
      // rotation 0 (source "none"). A pronounced classic correction
      // contradicted by any second opinion marks the input as
      // ambiguous, and on ambiguity the source is preserved rather
      // than either rotation applied. Only the neural-ALONE abstain
      // branch reads the threshold. Pinned by the weak/mid disagreeing
      // tests in AutoCorrectOrientationModelTest.
      val neuralGuess: OrientationGuess? = if (orientationModel != null && quad != null) {
        val modelInput: Warped? = if (orientWarped != null) orientWarped
        else if (warped != null) Warped(mp, mw, mh)
        else null
        if (modelInput != null) {
          try {
            orientationModel.predict(modelInput.pixels, modelInput.width, modelInput.height)
          } catch (_: Throwable) {
            // An optional model (missing runtime, OOM, linkage) must never
            // break the classic correction: fall back as if it were absent.
            null
          }
        } else {
          null
        }
      } else {
        null
      }
      val neuralRotation = neuralGuess?.rotationToApply?.takeIf { it in VALID_ROTATIONS }
      val neuralProbability = neuralGuess?.probability ?: 0f
      // The classic pipeline pronounces unless its rotation stays 0 for
      // a non-upright reason (abstention); "upright" with rotation 0 is
      // a confident vote the neural model can agree with.
      val classicPronounced = orientation.rotationDegrees != 0 || orientation.reason == "upright"
      // An invalid rotation never fires, even at high probability.
      // Agreement first (either engine alone may err confidently); the
      // threshold gates only the neural-alone abstain branch.
      val useNeural = neuralRotation != null && neuralRotation in VALID_ROTATIONS &&
        (neuralRotation == orientation.rotationDegrees && classicPronounced ||
          !classicPronounced && neuralProbability >= ORIENTATION_NEURAL_THRESHOLD)
      // T21 S5-S6 (L35): the pre-registered neural-alone rule. When
      // the agreement policy above abstains, the neural vote on this
      // same page warp still applies if it reaches 0.85 — including
      // a confident disagreement (veto override). Below 0.85 the
      // veto/abstain stands (S6 preserves the original).
      val useNeuralAlone = !useNeural && neuralRotation != null &&
        neuralRotation in VALID_ROTATIONS &&
        neuralProbability >= ORIENTATION_NEURAL_ALONE_THRESHOLD
      val rotation = when {
        useNeural -> neuralRotation!!
        useNeuralAlone -> neuralRotation!!
        // A neural vote that loses (disagreement with a pronounced
        // classic vote below 0.85, or below threshold on a classic
        // abstention) preserves the original (S6): an abstention
        // already carries rotation 0, a disagreement must not apply
        // either rotation.
        neuralRotation != null -> 0
        // No neural vote at all: the classic pipeline decides exactly
        // as today (no model == byte-identical classic).
        else -> orientation.rotationDegrees
      }
      // Provenance (D8): consulted whenever a model and a warp input
      // were present, whatever the vote; the raw vote otherwise.
      val neuralConsulted = orientationModel != null && quad != null
      val neuralRotationVoted = neuralGuess?.rotationToApply
      val neuralProbabilityVoted = neuralGuess?.probability?.toDouble()
      // T5 S6 (D8) provenance for edit_state.edit_json.
      val orientationSource = when {
        useNeural -> "neural"
        useNeuralAlone -> ORIENTATION_SOURCE_NEURAL_ALONE
        rotation != 0 || orientation.reason == "upright" -> "classic"
        else -> "none"
      }
      val orientationModelId = if (useNeural || useNeuralAlone) neuralGuess?.modelId else null
      val orientationModelVersion = if (useNeural || useNeuralAlone) neuralGuess?.modelVersion else null
      val orientationModelSha256 = if (useNeural || useNeuralAlone) neuralGuess?.modelSha256 else null
      val orientationProbability = when {
        useNeural || useNeuralAlone -> neuralProbability.toDouble()
        orientationSource == "classic" -> orientation.confidence
        else -> 0.0
      }
      // R9b S9b: with a quad accepted the skew is read on the warped
      // page; without one the straight frame has nothing to deskew
      // beyond the sharp-peak gate inside estimateSkew. R9d: the skew
      // is measured upright (post-rotation), matching the edit apply
      // order (quad, rotation, straighten).
      val upright = if (quad != null && warped != null && rotation != 0) {
        try {
          rotateWarped(mp, mw, mh, rotation)
        } catch (_: Exception) {
          null
        }
      } else if (warped != null) {
        Warped(mp, mw, mh)
      } else {
        null
      }
      // T22 S5: coarse projection sweep first (unchanged angles), then
      // the fine second stage on abstain (lower gate, ±5°, 0.25° steps,
      // prominence and block-consensus vetoes). The producing stage travels into
      // provenance with the angle.
      val (skew, straightenMethod) = if (upright != null && quad != null) {
        estimateStraighten(upright.pixels, upright.width, upright.height, EditMath.quadArea(quad))
      } else if (quad == null) {
        Pair(0.0, STRAIGHTEN_METHOD_NONE)
      } else {
        estimateStraighten(mp, mw, mh, EditMath.quadArea(quad))
      }
      // T5/T6 S5-S6 P4: the hull applies as-is — no trim folding. The
      // hull is an outer bound by construction ("never smaller than
      // either" quad); folding a trim measured on the desk-amplified
      // hull warp would eat back into the page and reintroduce exactly
      // the content-cutting the policy removes. S6 prefers the excess
      // background, so dark/skin/total trims stay ZERO here. The T9
      // rescue quad applies as-is for the same reason (outset DQ, never
      // smaller than the model quad).
      val hullApplied = cornerSource == CORNER_SOURCE_HULL
      val rescueApplied = cornerSource == CORNER_SOURCE_RESCUE
      // T13b C1: the containment DQ quad applies as-is, like the hull
      // and the rescue (outset model quad, never smaller than the model
      // quad) — no trim folding, S6 prefers the excess background.
      val containmentApplied = cornerSource == CORNER_SOURCE_CONTAINMENT
      val modelApplied = hullApplied || rescueApplied || containmentApplied
      var darkTrim = if (quad != null && warped != null && !modelApplied) estimateTrim(mp, mw, mh) else CropFractions.ZERO
      // R9b: a trim pinned at the cap on 3+ sides is a measurement
      // failure (dark desk on every side), never a correction.
      if (!darkTrim.isZero() && sidesAtCap(darkTrim) >= 3) darkTrim = CropFractions.ZERO
      // R9b S9c «not eat text»: a dark band carrying ink stays (the
      // mean gate above already spares shadowed paper; this veto keeps
      // deep-shadowed text from being cropped away). Runs on the dark
      // trim alone: the skin trim below is text-safe by construction
      // (it stops at the first non-skin paper slice, before any ink).
      if (!darkTrim.isZero() && quad != null && warped != null) {
        darkTrim = vetoTextBands(mp, mw, mh, darkTrim)
      }
      // R9d skin trim after the warp, starting past the applied dark
      // trim (a table band outside a thumb must not hide the thumb).
      // Folded into the quad like the existing trim, max 6 % per side,
      // only the sides whose edge carries skin. No text veto: paper
      // carries no skin (central guard inside SkinTrim), so the scan
      // stops at the paper margin before any ink.
      val skinTrim = if (quad != null && warped != null && !modelApplied) {
        try {
          SkinTrim.estimate(mp, mw, mh, darkTrim.left, darkTrim.top, darkTrim.right, darkTrim.bottom)
        } catch (_: Exception) {
          CropFractions.ZERO
        }
      } else {
        CropFractions.ZERO
      }
      var totalTrim = CropFractions(
        left = darkTrim.left + skinTrim.left,
        top = darkTrim.top + skinTrim.top,
        right = darkTrim.right + skinTrim.right,
        bottom = darkTrim.bottom + skinTrim.bottom
      )
      // R9b: sub-percent slivers are noise, not a correction (total).
      if (!totalTrim.isZero() && !isSignificantTrim(totalTrim)) totalTrim = CropFractions.ZERO
      if (quad != null && !totalTrim.isZero()) {
        // ImageEdit applies quad OR crop (quad wins), so the trim folds
        // into the quad corners; the result carries a quad only.
        val folded = try {
          EditMath.insetQuad(quad, totalTrim.left, totalTrim.top, totalTrim.right, totalTrim.bottom)
        } catch (_: Exception) {
          quad
        }
        val valid = if (EditMath.isValidQuad(folded)) folded else quad
        val aspect = aspectInfoFor(valid, rw, rh, focalPx, cornerSource != "none")
        return Result(
          valid, skew, CropFractions.ZERO, if (paperQuad != null) paperConfidence else confidence,
          rotation, orientation.confidence, orientation.reason, skinTrim, totalTrim,
          orientationSource, orientationModelId, orientationModelVersion, orientationModelSha256,
          orientationProbability, neuralConsulted, neuralRotationVoted, neuralProbabilityVoted,
          cornerSource = cornerSource,
          cornerModelId = cornerModelId,
          cornerModelVersion = cornerModelVersion,
          cornerModelSha256 = cornerModelSha256,
          cornerModelConfidence = cornerModelConfidence,
          cornerAgreementIoU = cornerAgreementIoU,
          cornerOutsetPct = cornerOutsetPct,
          cornerConsulted = cornerConsulted,
          straightenMethod = straightenMethod,
          aspectDecision = aspect.path,
          aspectProjective = aspect.projective,
          aspectEdge = aspect.edge
        )
      }
      if (quad != null) {
        // Quad accepted with no trims: still carries the rotation (the
        // editor shows it, Restablecer undoes it) and the folded-trim
        // log fields (zero).
        val aspect = aspectInfoFor(quad, rw, rh, focalPx, cornerSource != "none")
        return Result(
          quad, skew, CropFractions.ZERO, if (paperQuad != null) paperConfidence else confidence,
          rotation, orientation.confidence, orientation.reason, skinTrim, CropFractions.ZERO,
          orientationSource, orientationModelId, orientationModelVersion, orientationModelSha256,
          orientationProbability, neuralConsulted, neuralRotationVoted, neuralProbabilityVoted,
          cornerSource = cornerSource,
          cornerModelId = cornerModelId,
          cornerModelVersion = cornerModelVersion,
          cornerModelSha256 = cornerModelSha256,
          cornerModelConfidence = cornerModelConfidence,
          cornerAgreementIoU = cornerAgreementIoU,
          cornerOutsetPct = cornerOutsetPct,
          cornerConsulted = cornerConsulted,
          straightenMethod = straightenMethod,
          aspectDecision = aspect.path,
          aspectProjective = aspect.projective,
          aspectEdge = aspect.edge
        )
      }
      // T5c/T9 A: no quad means no warp — but the orientation is
      // still evaluated on the whole unwarped frame for a
      // rotation-only correction (same agreement policy, no crop or
      // trims). Without a neural model this is exactly the legacy
      // "no correction" result, so classic stays byte-identical.
      return fullFrameFallback(
        pixels, w, h, confidence, orientationModel,
        cornerModelId, cornerModelVersion, cornerModelSha256,
        cornerModelConfidence, cornerAgreementIoU, cornerConsulted,
        candidateQuad, candidateSource, candidateConfidence
      )
    } catch (_: Exception) {
      return Result(null, 0.0, CropFractions.ZERO, 0.0)
    }
  }

  /**
   * T5c/T9 S5-S6 (D5 agreement, S6 preservation): rotation-only
   * fallback on the whole unwarped frame when no quad applied.
   *
   * The classic [PageOrientation] vote runs on the detection frame
   * ([pixels]/[w]/[h], already downscaled) and the neural model votes
   * on that SAME input, under the same agreement policy as the page
   * path: the neural vote applies only on agreement with the classic
   * vote, or alone above [ORIENTATION_NEURAL_THRESHOLD] on classic
   * abstention; any disagreement (or no neural vote at all) preserves
   * the original with rotation 0. In particular the classic vote alone
   * never rotates the full frame — without a page the classic signal
   * is too weak to act on by itself, and classic mode with no model
   * returns exactly the legacy "no correction" result (byte-identical).
   *
   * The result carries no quad, no trims and no skew: a pure
   * quarter-turn the editor applies from the original (Restablecer
   * undoes it). Provenance records scope [ORIENTATION_SCOPE_FULL_FRAME]
   * with the consulted vote; corners stay source "none" with the
   * caller's corner fields preserved. Never throws.
   */
  private fun fullFrameFallback(
    pixels: IntArray,
    w: Int,
    h: Int,
    confidence: Double,
    orientationModel: OrientationModel?,
    cornerModelId: String?,
    cornerModelVersion: String?,
    cornerModelSha256: String?,
    cornerModelConfidence: Double,
    cornerAgreementIoU: Double?,
    cornerConsulted: Boolean,
    candidateQuad: List<EditMath.NPoint>? = null,
    candidateSource: String? = null,
    candidateConfidence: Double = 0.0,
    dqQuad: List<EditMath.NPoint>? = null,
    dqConfidence: Double = 0.0,
    dqPolicy: CropPolicy? = null,
    refPixels: IntArray? = null,
    refW: Int = 0,
    refH: Int = 0,
    focalPx: Double? = null,
    /**
     * T22 S5: accepted classic quad to mask the straighten measurement
     * with when the agreement abstained on it (null when classic found
     * nothing). The mask only selects where text is read.
     */
    maskQuad: List<EditMath.NPoint>? = null
  ): Result {
    val legacy = Result(
      null, 0.0, CropFractions.ZERO, confidence,
      cornerSource = "none",
      cornerModelId = cornerModelId,
      cornerModelVersion = cornerModelVersion,
      cornerModelSha256 = cornerModelSha256,
      cornerModelConfidence = cornerModelConfidence,
      cornerAgreementIoU = cornerAgreementIoU,
      cornerConsulted = cornerConsulted,
      candidateQuad = candidateQuad,
      candidateSource = candidateSource,
      candidateConfidence = candidateConfidence
    )
    // T22 S5: without any model the classic vote alone never rotates the
    // full frame — but when it confidently reads the frame upright, the
    // residual tilt is still measurable with the page-path estimator.
    // Anything else keeps the legacy "no correction" result, so classic
    // stays byte-identical there. Never throws.
    // T22 S5 page mask for the straighten measurement, preferred
    // order: pickStraightenMask (confident whole-page DQ, else a
    // covering classic quad, else the unmasked frame). A partial
    // text-lock would measure one page side of a spread and derotate
    // the whole output by it (S6: abstain instead). Translation-invariant
    // angles: the mask only selects where text is read, it never warps.
    // Erode a kept mask toward the page interior (the trim fold later
    // cuts these same dark bands on the page path; the frame path never
    // folds, so the mask would otherwise read desk texture as page tilt).
    // A degenerate inset keeps the original mask.
    val maskBase = pickStraightenMask(dqQuad, maskQuad)?.let { q ->
      try {
        val inset = EditMath.insetQuad(q, 0.03, 0.03, 0.03, 0.03)
        if (EditMath.isValidQuad(inset)) inset else q
      } catch (_: Exception) {
        q
      }
    }
    if (orientationModel == null) {
      return try {
        val voted = PageOrientation.estimate(pixels, w, h)
        if (voted.rotationDegrees == 0 && voted.reason == "upright") {
          val (deg, method) = estimateStraightenMasked(pixels, w, h, maskBase, true)
          if (deg != 0.0) legacy.copy(straightenDegrees = deg, straightenMethod = method) else legacy
        } else {
          legacy
        }
      } catch (_: Exception) {
        legacy
      }
    }
    // T20 S5-S6: DQ-crop vote before the full frame. When the corner
    // agreement abstained but a geometrically valid model quad meets
    // the policy model floor, warp it at full detail and vote with the
    // page-path agreement (agree any-prob, abstain-alone >= 0.90; any
    // disagreement preserves for the full-frame attempt below). A
    // confident DQ crop isolates the page (less desk clutter) so the
    // neural vote is page-like instead of full-frame-weak. When it
    // yields no rotation the existing full-frame vote still runs, so
    // previous full-frame behavior is preserved.
    if (dqQuad != null && dqPolicy != null &&
      dqConfidence >= dqPolicy.modelMinConf && validModelQuad(dqQuad)
    ) {
      try {
        val clamped = rescueQuadFor(dqQuad, w, h, 0.0)
        if (clamped != null) {
          val hasRef = refPixels != null && refW > 0 && refH > 0 &&
            refPixels.size >= refW * refH
          val dqWarped = if (hasRef) {
            try {
              warpQuad(
                refPixels!!, refW, refH, clamped, focalPx,
                PageOrientation.ORIENTATION_LONG_EDGE, false
              )
            } catch (_: Exception) {
              null
            }
          } else {
            null
          } ?: try {
            warpQuad(
              pixels, w, h, clamped, null,
              PageOrientation.ORIENTATION_LONG_EDGE, false
            )
          } catch (_: Exception) {
            null
          }
          if (dqWarped != null) {
            val dqClassic = try {
              PageOrientation.estimate(dqWarped.pixels, dqWarped.width, dqWarped.height)
            } catch (_: Exception) {
              PageOrientation.Result(0, 0.0, "failed", 1.0, 0.0)
            }
            val dqGuess = try {
              orientationModel.predict(dqWarped.pixels, dqWarped.width, dqWarped.height)
            } catch (_: Throwable) {
              null
            }
            val dqNeuralRot = dqGuess?.rotationToApply?.takeIf { it in VALID_ROTATIONS }
            val dqNeuralProb = dqGuess?.probability ?: 0f
            val dqPronounced = dqClassic.rotationDegrees != 0 || dqClassic.reason == "upright"
            // T20 S6 hardening (same as the full frame): a weak
            // agreement (correlated classic+neural failure, e.g. 0.54)
            // must not rotate. Agreement needs 0.85; abstain-alone
            // needs D5 0.90.
            val dqAgree = dqNeuralRot != null && dqNeuralRot in VALID_ROTATIONS &&
              dqNeuralRot == dqClassic.rotationDegrees && dqPronounced &&
              dqNeuralProb >= ORIENTATION_FULL_FRAME_AGREEMENT_THRESHOLD
            val dqUse = dqNeuralRot != null && dqNeuralRot in VALID_ROTATIONS &&
              (dqAgree || !dqPronounced && dqNeuralProb >= ORIENTATION_NEURAL_THRESHOLD)
            // T21 S5-S6 (L35): neural-alone on the DQ crop. When the
            // agreement policy above abstains, the DQ neural vote
            // still applies on this same crop if it reaches 0.85 —
            // including a confident disagreement. Below 0.85 the
            // existing full-frame fallback below still runs, so
            // previous behavior is preserved.
            val dqUseAlone = !dqUse && dqNeuralRot != null &&
              dqNeuralRot in VALID_ROTATIONS &&
              dqNeuralProb >= ORIENTATION_NEURAL_ALONE_THRESHOLD
            if (dqUse || dqUseAlone) {
              val dqAlone = !dqUse
              // T22 S5: the rotation was decided on the isolated DQ page,
              // so the residual tilt is measured on the upright frame
              // masked to the page (a warp would bend under a rotated DQ
              // quad; the mask only selects text). The output stays
              // rotation-only (no quad is applied); only the straighten
              // is new. Never throws: any failure keeps 0/none.
              val dqStraighten = try {
                val uprightFrame = rotateWarped(pixels, w, h, dqNeuralRot!!)
                if (uprightFrame != null) {
                  val maskRot = maskBase?.let { rotateQuadPoints(it, w, h, dqNeuralRot) }
                  estimateStraightenMasked(
                    uprightFrame.pixels, uprightFrame.width, uprightFrame.height, maskRot, true
                  )
                } else {
                  Pair(0.0, STRAIGHTEN_METHOD_NONE)
                }
              } catch (_: Exception) {
                Pair(0.0, STRAIGHTEN_METHOD_NONE)
              }
              return Result(
                null, dqStraighten.first, CropFractions.ZERO, confidence,
                dqNeuralRot!!, dqClassic.confidence, dqClassic.reason,
                CropFractions.ZERO, CropFractions.ZERO,
                if (dqAlone) ORIENTATION_SOURCE_NEURAL_ALONE else "neural",
                dqGuess?.modelId,
                dqGuess?.modelVersion,
                dqGuess?.modelSha256,
                dqNeuralProb.toDouble(),
                true,
                dqGuess?.rotationToApply,
                dqGuess?.probability?.toDouble(),
                cornerSource = "none",
                cornerModelId = cornerModelId,
                cornerModelVersion = cornerModelVersion,
                cornerModelSha256 = cornerModelSha256,
                cornerModelConfidence = cornerModelConfidence,
                cornerAgreementIoU = cornerAgreementIoU,
                cornerConsulted = cornerConsulted,
                orientationScope = ORIENTATION_SCOPE_DQ_CROP,
                candidateQuad = candidateQuad,
                candidateSource = candidateSource,
                candidateConfidence = candidateConfidence,
                straightenMethod = dqStraighten.second
              )
            }
          }
        }
      } catch (_: Exception) {
      }
    }
    return try {
      val classic = try {
        PageOrientation.estimate(pixels, w, h)
      } catch (_: Exception) {
        PageOrientation.Result(0, 0.0, "failed", 1.0, 0.0)
      }
      val guess = try {
        orientationModel.predict(pixels, w, h)
      } catch (_: Throwable) {
        null
      }
      val neuralRotation = guess?.rotationToApply?.takeIf { it in VALID_ROTATIONS }
      val neuralProbability = guess?.probability ?: 0f
      val classicPronounced = classic.rotationDegrees != 0 || classic.reason == "upright"
      // Full-frame hardening (see gate KDoc): agreement needs 0.85,
      // abstain-alone needs D5 0.90; any disagreement preserves the
      // original (S6).
      val agree = neuralRotation != null && neuralRotation in VALID_ROTATIONS &&
        neuralRotation == classic.rotationDegrees && classicPronounced
      val useNeural = neuralRotation != null && neuralRotation in VALID_ROTATIONS &&
        ((agree && neuralProbability >= ORIENTATION_FULL_FRAME_AGREEMENT_THRESHOLD) ||
          !classicPronounced && neuralProbability >= ORIENTATION_NEURAL_THRESHOLD)
      // T21 S5-S6 (L35): neural-alone on the full frame. When the
      // agreement policy above abstains, the full-frame neural vote
      // still applies if it reaches 0.85 — including a confident
      // disagreement (veto override). Below 0.85 the original is
      // preserved (S6).
      val useNeuralAlone = !useNeural && neuralRotation != null &&
        neuralRotation in VALID_ROTATIONS &&
        neuralProbability >= ORIENTATION_NEURAL_ALONE_THRESHOLD
      val rotation = if (useNeural || useNeuralAlone) neuralRotation!! else 0
      val source = when {
        useNeural -> "neural"
        useNeuralAlone -> ORIENTATION_SOURCE_NEURAL_ALONE
        else -> "none"
      }
      // T22 S5: the rotation is decided, so the frame it yields is meant
      // upright and the residual tilt is measurable on it (rotated
      // upright first): an applied rotation, a confident neural-alone
      // vote, or a quiet classic (+agreeing neural) upright. An
      // undecided frame (abstain/veto over a possibly sideways page)
      // keeps 0/none: measuring a non-upright frame would be garbage.
      // Never throws.
      val quietUpright = rotation == 0 && classic.rotationDegrees == 0 &&
        classic.reason == "upright" && (neuralRotation == null || neuralRotation == 0)
      val decidedFrame = useNeural || useNeuralAlone || rotation != 0 || quietUpright
      val frameStraighten = if (decidedFrame) {
        try {
          val uprightFrame = rotateWarped(pixels, w, h, rotation)
          if (uprightFrame != null) {
            val maskRot = maskBase?.let { rotateQuadPoints(it, w, h, rotation) }
            estimateStraightenMasked(
              uprightFrame.pixels, uprightFrame.width, uprightFrame.height, maskRot, true
            )
          } else {
            Pair(0.0, STRAIGHTEN_METHOD_NONE)
          }
        } catch (_: Exception) {
          Pair(0.0, STRAIGHTEN_METHOD_NONE)
        }
      } else {
        Pair(0.0, STRAIGHTEN_METHOD_NONE)
      }
      Result(
        null, frameStraighten.first, CropFractions.ZERO, confidence,
        rotation, classic.confidence, classic.reason,
        CropFractions.ZERO, CropFractions.ZERO,
        source,
        if (useNeural || useNeuralAlone) guess?.modelId else null,
        if (useNeural || useNeuralAlone) guess?.modelVersion else null,
        if (useNeural || useNeuralAlone) guess?.modelSha256 else null,
        if (useNeural || useNeuralAlone) neuralProbability.toDouble() else 0.0,
        true,
        guess?.rotationToApply,
        guess?.probability?.toDouble(),
        cornerSource = "none",
        cornerModelId = cornerModelId,
        cornerModelVersion = cornerModelVersion,
        cornerModelSha256 = cornerModelSha256,
        cornerModelConfidence = cornerModelConfidence,
        cornerAgreementIoU = cornerAgreementIoU,
        cornerConsulted = cornerConsulted,
        orientationScope = ORIENTATION_SCOPE_FULL_FRAME,
        candidateQuad = candidateQuad,
        candidateSource = candidateSource,
        candidateConfidence = candidateConfidence,
        straightenMethod = frameStraighten.second
      )
    } catch (_: Exception) {
      legacy
    }
  }

  /**
   * R9d: exact clockwise rotation of a warped image for the upright
   * skew measure (no interpolation, pure index remap). [rotation] is
   * the correction to apply (0/90/180/270). 90/270 swap the dimensions.
   */
  fun rotateWarped(pixels: IntArray, w: Int, h: Int, rotation: Int): Warped? {
    try {
      val rot = ((rotation % 360) + 360) % 360
      if (rot == 0) return Warped(pixels.copyOf(w * h), w, h)
      if (w <= 0 || h <= 0 || pixels.size < w * h) return null
      if (rot == 180) {
        val out = IntArray(w * h)
        for (y in 0 until h) {
          for (x in 0 until w) {
            out[(h - 1 - y) * w + (w - 1 - x)] = pixels[y * w + x]
          }
        }
        return Warped(out, w, h)
      }
      if (rot == 90) {
        val out = IntArray(w * h)
        for (y in 0 until h) {
          if (y % 128 == 0 && interrupted()) return null
          for (x in 0 until w) {
            out[x * h + (h - 1 - y)] = pixels[y * w + x]
          }
        }
        return Warped(out, h, w)
      }
      if (rot == 270) {
        val out = IntArray(w * h)
        for (y in 0 until h) {
          if (y % 128 == 0 && interrupted()) return null
          for (x in 0 until w) {
            out[(w - 1 - x) * h + y] = pixels[y * w + x]
          }
        }
        return Warped(out, h, w)
      }
      return null
    } catch (_: Exception) {
      return null
    }
  }

  /**
   * S9a high gate over a [CornerDetect] suggestion: confidence >= 0.6,
   * area 20-90 %, convex with sane angles (re-checked in normalized
   * space), and not a near-identity full frame.
   */
  fun acceptQuad(result: CornerDetect.SuggestResult): Boolean {
    if (!result.confidence.isFinite() || result.confidence < QUAD_MIN_CONFIDENCE) return false
    val quad = result.quad
    if (!EditMath.isValidQuad(quad)) return false
    val area = EditMath.quadArea(quad)
    if (!area.isFinite() || area < QUAD_MIN_AREA || area > QUAD_MAX_AREA) return false
    // isConvex/anglesSane scale normalized corners by (w, h): any square
    // size keeps the proportions, so the check is scale-free.
    if (!CornerDetect.isConvex(quad, 1000, 1000)) return false
    if (!CornerDetect.anglesSane(quad, 1000, 1000)) return false
    if (isNearFullFrame(quad)) return false
    return true
  }

  /** True when the quad is the whole frame within [IDENTITY_MARGIN]. */
  fun isNearFullFrame(quad: List<EditMath.NPoint>): Boolean =
    EditMath.isNearFullFrame(quad, IDENTITY_MARGIN)

  /**
   * T26 S6 («ante la duda, conservar»): the high gate plus the
   * degenerate-geometry rail, in the pixel space the quad is
   * normalized to ([imageW] x [imageH]: detection-frame for every
   * [correct] call site). A degenerate quad abstains exactly like a
   * gate failure — the original is preserved. Never throws.
   */
  fun acceptQuadAt(result: CornerDetect.SuggestResult, imageW: Int, imageH: Int): Boolean {
    if (!acceptQuad(result)) return false
    return try {
      !EditMath.isDegenerateQuad(result.quad, imageW, imageH)
    } catch (_: Exception) {
      false
    }
  }

  /**
   * T26 S5/S6: aspect-guard provenance for an applied quad, measured
   * in the refine/warp pixel space (scale-invariant with the full-res
   * `ImageEdit.apply` decision on the same normalized quad). [guard]
   * mirrors the sizing actually used (model-path quads only); a legacy
   * sizing reports the legacy-style decision. Never throws: any failure
   * reports [EditMath.ASPECT_PATH_NONE].
   */
  private fun aspectInfoFor(
    quad: List<EditMath.NPoint>,
    imageW: Int,
    imageH: Int,
    focalPx: Double?,
    guard: Boolean
  ): EditMath.AspectDecision =
    try {
      if (!guard) {
        val projective = EditMath.estimateAspect(quad, imageW, imageH, focalPx)
        if (projective == null) {
          EditMath.AspectDecision(null, EditMath.quadAspectEdge(quad, imageW, imageH), EditMath.ASPECT_PATH_EDGE_NULL)
        } else {
          EditMath.AspectDecision(projective, EditMath.quadAspectEdge(quad, imageW, imageH), EditMath.ASPECT_PATH_PROJECTIVE)
        }
      } else {
        EditMath.quadAspectDecision(quad, imageW, imageH, focalPx)
      }
    } catch (_: Exception) {
      EditMath.AspectDecision(null, null, EditMath.ASPECT_PATH_NONE)
    }

  /**
   * T5/T6 S5-S6 P4: plausibility gate for a corner-model quad. Four
   * finite corners in normalized coordinates, tolerating the same
   * slight overshoot as the reference detector (a corner may sit up to
   * 25% outside the frame, never wildly off-image). Anything else is a
   * model failure and the caller falls back to classic.
   */
  internal fun validModelQuad(quad: List<EditMath.NPoint>): Boolean {
    if (quad.size != 4) return false
    for (p in quad) {
      if (!p.x.isFinite() || !p.y.isFinite()) return false
      if (p.x < -0.25 || p.x > 1.25 || p.y < -0.25 || p.y > 1.25) return false
    }
    return true
  }

  /**
   * T5/T6 S5-S6 P4: IoU of two normalized quads by grid rasterization
   * (256x256 cells over the unit square, even-odd rule), the same
   * methodology as `scripts/ml-bench/corner_policy.py` (which
   * rasterizes at image resolution via `cv2.fillPoly`). Deterministic,
   * pure Kotlin, robust to any simple quad shape.
   */
  internal fun quadIoU(a: List<EditMath.NPoint>, b: List<EditMath.NPoint>, grid: Int = 256): Double {
    if (a.size != 4 || b.size != 4 || grid <= 0) return Double.NaN
    var inter = 0
    var union = 0
    for (gy in 0 until grid) {
      val py = (gy + 0.5) / grid
      for (gx in 0 until grid) {
        val px = (gx + 0.5) / grid
        val p = EditMath.NPoint(px, py)
        val ina = quadContains(a, p)
        val inb = quadContains(b, p)
        if (ina && inb) inter++
        if (ina || inb) union++
      }
    }
    if (union == 0) return Double.NaN
    return inter.toDouble() / union.toDouble()
  }

  /**
   * T13b S5-S6 (C1): containment of the classic quad inside the model
   * quad, by the same 256-grid rasterization as [quadIoU]. Returns
   * (coverage, area ratio): inter(classic, model) / area(classic) and
   * area(classic) / area(model); null when the classic raster is empty
   * (degenerate input, never a containment). Pure and total: out of
   * range quads simply rasterize empty, never throw.
   */
  /**
   * T13b S5-S6 (C1) containment predicate: the classic quad sits inside
   * the model quad (coverage >= [CORNER_CONTAINMENT_COVERAGE]) while
   * being notably smaller (area ratio < [CORNER_CONTAINMENT_RATIO]).
   */
  internal fun containedQuad(
    classicQuad: List<EditMath.NPoint>,
    modelQuad: List<EditMath.NPoint>
  ): Boolean {
    val (coverage, ratio) = classicInsideModel(classicQuad, modelQuad) ?: return false
    return coverage >= CORNER_CONTAINMENT_COVERAGE && ratio < CORNER_CONTAINMENT_RATIO
  }

  internal fun classicInsideModel(
    classicQuad: List<EditMath.NPoint>,
    modelQuad: List<EditMath.NPoint>,
    grid: Int = 256
  ): Pair<Double, Double>? {
    if (classicQuad.size != 4 || modelQuad.size != 4 || grid <= 0) return null
    var inter = 0
    var classicArea = 0
    var modelArea = 0
    for (gy in 0 until grid) {
      val py = (gy + 0.5) / grid
      for (gx in 0 until grid) {
        val px = (gx + 0.5) / grid
        val p = EditMath.NPoint(px, py)
        val ina = quadContains(classicQuad, p)
        val inb = quadContains(modelQuad, p)
        if (ina) classicArea++
        if (inb) modelArea++
        if (ina && inb) inter++
      }
    }
    if (classicArea == 0 || modelArea == 0) return null
    return Pair(
      inter.toDouble() / classicArea.toDouble(),
      classicArea.toDouble() / modelArea.toDouble()
    )
  }

  /**
   * Boundary-inclusive point-in-quad test (works for any simple quad).
   * A corner lying exactly on the hull edge counts as contained: the
   * hull guarantee ("must contain both quads") is about touching, not
   * strict interior.
   */
  internal fun quadContains(quad: List<EditMath.NPoint>, p: EditMath.NPoint): Boolean {
    for (i in quad.indices) {
      val a = quad[i]
      val b = quad[(i + 1) % quad.size]
      if (onSegment(a, b, p)) return true
    }
    var inside = false
    var j = quad.size - 1
    for (i in quad.indices) {
      val a = quad[i]
      val b = quad[j]
      if ((a.y > p.y) != (b.y > p.y) &&
        p.x < (b.x - a.x) * (p.y - a.y) / (b.y - a.y) + a.x
      ) inside = !inside
      j = i
    }
    return inside
  }

  /** True when [p] lies on the segment a-b (within 1e-9). */
  internal fun onSegment(a: EditMath.NPoint, b: EditMath.NPoint, p: EditMath.NPoint): Boolean {
    val cross = (b.x - a.x) * (p.y - a.y) - (b.y - a.y) * (p.x - a.x)
    if (kotlin.math.abs(cross) > 1e-9) return false
    return p.x >= minOf(a.x, b.x) - 1e-9 && p.x <= maxOf(a.x, b.x) + 1e-9 &&
      p.y >= minOf(a.y, b.y) - 1e-9 && p.y <= maxOf(a.y, b.y) + 1e-9
  }

  /**
   * T5/T6 S5-S6 P4: the hull of two agreeing quads reduced to a quad.
   * Tight fit: for each corner take the corner of the two input quads
   * that is farther from the quads' centroid along that corner's
   * diagonal direction (the perspective-aware outermost choice); it must
   * be a valid quad containing all eight corners (small tolerance),
   * else only the violating edges move outward minimally (edge lines
   * shift to cover the farthest vertex, corners re-intersected), which
   * keeps the perspective shape tight instead of rectifying it. Fallback:
   * the axis-aligned bounding box of all eight corners as a quad — but
   * only when both quads are near axis-aligned, where the box IS tight;
   * on rotated/perspective quads the box would add background the
   * scorer reads as lost correctness, so the fit returns null and the
   * caller abstains (S6). Every fit errs toward excess background (never
   * smaller than either quad). Returns null when no fit validates — the
   * caller then abstains. The caller re-validates the fit with
   * [acceptQuad].
   */
  internal fun hullQuadFor(
    classic: List<EditMath.NPoint>,
    model: List<EditMath.NPoint>
  ): List<EditMath.NPoint>? {
    if (classic.size != 4 || model.size != 4) return null
    val pts = classic + model
    val ox = pts.sumOf { it.x } / 8.0
    val oy = pts.sumOf { it.y } / 8.0
    if (!ox.isFinite() || !oy.isFinite()) return null
    // Per-corner diagonal pick: the corner farther from the centroid
    // along the corner-mean direction. Axis-blind min/max (TL takes the
    // minima, ...) misfires on rotated quads, where "top-left" is not
    // the min-x/min-y corner; the diagonal projection is.
    val picked = (0 until 4).map { i ->
      val mx = (classic[i].x + model[i].x) / 2.0
      val my = (classic[i].y + model[i].y) / 2.0
      var dx = mx - ox
      var dy = my - oy
      val n = sqrt(dx * dx + dy * dy)
      if (!(n > 1e-12)) return null
      dx /= n
      dy /= n
      val dc = (classic[i].x - ox) * dx + (classic[i].y - oy) * dy
      val dm = (model[i].x - ox) * dx + (model[i].y - oy) * dy
      if (dm > dc) model[i] else classic[i]
    }
    if (EditMath.isValidQuad(picked) && containsAll(picked, pts)) return picked
    // Only the violating edges move outward minimally; a self-crossing
    // or degenerate pick cannot be edge-expanded, so it fails here.
    val expanded = expandEdgesToContain(picked, pts)
    if (expanded != null) return expanded
    // Near axis-aligned the bounding box is tight: keep it. Otherwise
    // the box would rectify the perspective (excess background the
    // scorer reads as lost correctness), so abstain instead.
    if (!isNearAxisAlignedQuad(classic) || !isNearAxisAlignedQuad(model)) return null
    var minX = Double.POSITIVE_INFINITY
    var minY = Double.POSITIVE_INFINITY
    var maxX = Double.NEGATIVE_INFINITY
    var maxY = Double.NEGATIVE_INFINITY
    for (p in pts) {
      if (p.x < minX) minX = p.x
      if (p.y < minY) minY = p.y
      if (p.x > maxX) maxX = p.x
      if (p.y > maxY) maxY = p.y
    }
    if (!minX.isFinite() || !minY.isFinite() || !maxX.isFinite() || !maxY.isFinite()) return null
    val box = listOf(
      EditMath.NPoint(minX, minY),
      EditMath.NPoint(maxX, minY),
      EditMath.NPoint(maxX, maxY),
      EditMath.NPoint(minX, maxY)
    )
    return if (EditMath.isValidQuad(box)) box else null
  }

  /**
   * True when every point of [pts] lies inside the convex [quad] (edge
   * half-planes, 1e-7 tolerance: touching counts as contained). The
   * quad must be convex with consistent winding; anything else fails.
   */
  internal fun containsAll(quad: List<EditMath.NPoint>, pts: List<EditMath.NPoint>): Boolean {
    if (quad.size != 4) return false
    var s = 0.0
    for (i in 0 until 4) {
      val a = quad[i]
      val b = quad[(i + 1) % 4]
      s += a.x * b.y - b.x * a.y
    }
    if (!s.isFinite() || kotlin.math.abs(s) < 1e-12) return false
    val ccw = s > 0
    for (i in 0 until 4) {
      val a = quad[i]
      val b = quad[(i + 1) % 4]
      val dx = b.x - a.x
      val dy = b.y - a.y
      val len = sqrt(dx * dx + dy * dy)
      if (!(len > 1e-12)) return false
      // Outward unit normal: interior is left iff counter-clockwise.
      val nx = if (ccw) dy / len else -dy / len
      val ny = if (ccw) -dx / len else dx / len
      val c = nx * a.x + ny * a.y
      for (p in pts) {
        if (!p.x.isFinite() || !p.y.isFinite()) return false
        if (nx * p.x + ny * p.y - c > 1e-7) return false
      }
    }
    return true
  }

  /**
   * Minimal outward edge expansion: each edge line of the convex [quad]
   * shifts outward (parallel) just enough to cover the farthest point of
   * [pts] outside it; corners are re-intersected from the shifted lines,
   * so edge orientations (the perspective shape) are preserved. Returns
   * null when the base is not a valid convex quad, shifted lines run
   * near-parallel, or the result is not a valid quad containing [pts].
   */
  internal fun expandEdgesToContain(
    quad: List<EditMath.NPoint>,
    pts: List<EditMath.NPoint>
  ): List<EditMath.NPoint>? {
    if (!EditMath.isValidQuad(quad)) return null
    var s = 0.0
    for (i in 0 until 4) {
      val a = quad[i]
      val b = quad[(i + 1) % 4]
      s += a.x * b.y - b.x * a.y
    }
    if (!s.isFinite() || kotlin.math.abs(s) < 1e-12) return null
    val ccw = s > 0
    val nx = DoubleArray(4)
    val ny = DoubleArray(4)
    val c = DoubleArray(4)
    for (i in 0 until 4) {
      val a = quad[i]
      val b = quad[(i + 1) % 4]
      val dx = b.x - a.x
      val dy = b.y - a.y
      val len = sqrt(dx * dx + dy * dy)
      if (!(len > 1e-12)) return null
      nx[i] = if (ccw) dy / len else -dy / len
      ny[i] = if (ccw) -dx / len else dx / len
      c[i] = nx[i] * a.x + ny[i] * a.y
    }
    for (i in 0 until 4) {
      var need = 0.0
      for (p in pts) {
        if (!p.x.isFinite() || !p.y.isFinite()) return null
        val d = nx[i] * p.x + ny[i] * p.y - c[i]
        if (d > need) need = d
      }
      if (need > 1e-9) c[i] += need
    }
    // Corner i is the meeting of incoming edge (i+3)%4 and edge i.
    val out = (0 until 4).map { i ->
      val a = (i + 3) % 4
      val det = nx[a] * ny[i] - nx[i] * ny[a]
      if (kotlin.math.abs(det) < 1e-12) return null
      EditMath.NPoint(
        (c[a] * ny[i] - c[i] * ny[a]) / det,
        (nx[a] * c[i] - nx[i] * c[a]) / det
      )
    }
    if (!EditMath.isValidQuad(out)) return null
    if (!containsAll(out, pts)) return null
    return out
  }

  /**
   * True when the quad is near axis-aligned: every edge runs within 12
   * degrees of horizontal/vertical AND the quad fills at least 90 % of
   * its bounding box. Only there is the bbox fallback tight; rotated or
   * keystoned quads fail here and the hull fit abstains instead.
   */
  internal fun isNearAxisAlignedQuad(quad: List<EditMath.NPoint>): Boolean {
    if (quad.size != 4) return false
    val tol = Math.toRadians(12.0)
    val halfPi = Math.PI / 2.0
    for (i in 0 until 4) {
      val a = quad[i]
      val b = quad[(i + 1) % 4]
      if (!a.x.isFinite() || !a.y.isFinite() || !b.x.isFinite() || !b.y.isFinite()) return false
      val ang = kotlin.math.atan2(b.y - a.y, b.x - a.x)
      val m = ((ang % halfPi) + halfPi) % halfPi
      val dev = minOf(m, halfPi - m)
      if (!(dev <= tol)) return false
    }
    var minX = Double.POSITIVE_INFINITY
    var minY = Double.POSITIVE_INFINITY
    var maxX = Double.NEGATIVE_INFINITY
    var maxY = Double.NEGATIVE_INFINITY
    for (p in quad) {
      if (p.x < minX) minX = p.x
      if (p.y < minY) minY = p.y
      if (p.x > maxX) maxX = p.x
      if (p.y > maxY) maxY = p.y
    }
    val box = (maxX - minX) * (maxY - minY)
    if (!(box > 1e-12)) return false
    return EditMath.quadArea(quad) / box >= 0.90
  }

  /**
   * T9 rescue safety outset: each model corner moves outward from the
   * centroid by [outsetPct]% of the page diagonal (sqrt(w²+h²) in pixels),
   * clamped to [0,1]. Mirrors `rescue_outset_px` in
   * `scripts/ml-bench/corner_policy.py` (pixel math, then clamp). k=0 is
   * the clamped DQ quad itself. Returns null when the input is not four
   * points or the clamped quad is not valid — the caller then abstains.
   * The caller re-validates the fit with [acceptQuad].
   *
   * T27 S5/S6: [outsetPct] may be NEGATIVE (the T27 user table carries
   * -0.5 % at L5): a negative margin moves each corner TOWARD the
   * centroid by |outsetPct|% of the diagonal — an inset INTO the page —
   * before the same clamp. The inset quad is still validated
   * ([EditMath.isValidQuad]): a collapsed or inverted inset returns
   * null and the caller abstains (S6), exactly like an invalid outset.
   * The existing outset-only fallback contract ("only the outset breaks
   * the gate" keeps the unexpanded quad) is sign-agnostic: with a
   * negative margin the unexpanded quad is the LARGER one, so the
   * fallback keeps more page, never less.
   */
  internal fun rescueQuadFor(
    modelQuad: List<EditMath.NPoint>,
    w: Int,
    h: Int,
    outsetPct: Double = CORNER_RESCUE_OUTSET_PCT
  ): List<EditMath.NPoint>? {
    if (modelQuad.size != 4 || w <= 0 || h <= 0) return null
    if (!outsetPct.isFinite()) return null
    if (outsetPct == 0.0) {
      val clamped = modelQuad.map { p ->
        EditMath.NPoint(p.x.coerceIn(0.0, 1.0), p.y.coerceIn(0.0, 1.0))
      }
      return if (EditMath.isValidQuad(clamped)) clamped else null
    }
    val px = modelQuad.map { p -> Pair(p.x * (w - 1), p.y * (h - 1)) }
    val cx = px.sumOf { it.first } / 4.0
    val cy = px.sumOf { it.second } / 4.0
    val diag = sqrt(w.toDouble() * w + h.toDouble() * h)
    val d = outsetPct / 100.0 * diag
    if (!d.isFinite()) return null
    val outPx = px.map { (x, y) ->
      val vx = x - cx
      val vy = y - cy
      val n = sqrt(vx * vx + vy * vy)
      if (n < 1e-9) Pair(x, y)
      // T27 S6: an inset larger than the corner's distance to the
      // centroid would cross it (and, after clamping, could land as a
      // small valid-looking quad on the wrong side of the page): a
      // collapsed inset is geometrically meaningless, so there is no
      // quad — the caller falls back to the unexpanded quad (more page,
      // S6-safe) or abstains. Outsets only ever grow, so they need no
      // such guard (the area gate rejects a clamped full frame).
      else if (d < 0.0 && n + d <= 1e-9) return null
      else Pair(x + vx / n * d, y + vy / n * d)
    }
    val norm = outPx.map { (x, y) ->
      EditMath.NPoint(
        (x / (w - 1)).coerceIn(0.0, 1.0),
        (y / (h - 1)).coerceIn(0.0, 1.0)
      )
    }
    return if (EditMath.isValidQuad(norm)) norm else null
  }

  /**
   * T12 A: candidate tail for [describe]. Empty when no candidate
   * travels, so model-less/classic logs stay byte-identical.
   */
  private fun candidateSummary(result: Result): String {
    if (result.candidateQuad == null) return ""
    return "candidateSource=${result.candidateSource} " +
      "candidateConfidence=${result.candidateConfidence} "
  }

  /**
   * T12 A S5-S6: best-candidate quad on policy abstain (additive,
   * pure). Preferred order: the agreement hull of both quads (outer
   * bound, S6-safe), else the classic quad, else a confident model
   * quad (same [CORNER_RESCUE_THRESHOLD] gate as the rescue) with the
   * rescue outset applied. Returns the quad, its source and the
   * confidence to record, or null when there is nothing worth
   * proposing. Never throws. The caller attaches it only to abstain
   * results; the applied hull/rescue returns ignore it, so the
   * background correction never applies the candidate.
   */
  internal fun bestCandidate(
    classicQuad: List<EditMath.NPoint>?,
    classicConfidence: Double,
    guess: CornerGuess?,
    w: Int,
    h: Int
  ): Triple<List<EditMath.NPoint>, String, Double>? {
    return try {
      if (classicQuad != null && guess != null) {
        val hull = hullQuadFor(classicQuad, guess.quad)
        if (hull != null && EditMath.isValidQuad(hull)) {
          return Triple(hull, CANDIDATE_SOURCE_HULL, guess.confidence)
        }
        if (EditMath.isValidQuad(classicQuad)) {
          return Triple(classicQuad, CANDIDATE_SOURCE_CLASSIC, classicConfidence)
        }
        return null
      }
      if (classicQuad != null) {
        if (!EditMath.isValidQuad(classicQuad)) return null
        return Triple(classicQuad, CANDIDATE_SOURCE_CLASSIC, classicConfidence)
      }
      if (guess != null && guess.confidence >= CORNER_RESCUE_THRESHOLD) {
        val rescued = rescueQuadFor(guess.quad, w, h, CORNER_RESCUE_OUTSET_PCT)
          ?: rescueQuadFor(guess.quad, w, h, 0.0)
        if (rescued != null) return Triple(rescued, CANDIDATE_SOURCE_MODEL, guess.confidence)
      }
      null
    } catch (_: Exception) {
      null
    }
  }

  /**
   * R9c S9b paper-consistency veto: a genuine tightening cannot change
   * the sheet's paper size. When the focal length is known ([focalPx]
   * for the [w] x [h] image) and the coarse and refined aspects snap to
   * DIFFERENT standard papers, the refinement locked onto clutter
   * (field o3: coarse √2, refined Carta via a keyboard row) — false
   * means keep the coarse quad. Anything unsnapped or unknown-focal
   * passes (true): only a paper change vetoes.
   */
  fun paperConsistent(
    coarse: List<EditMath.NPoint>,
    refined: List<EditMath.NPoint>,
    w: Int,
    h: Int,
    focalPx: Double?
  ): Boolean {
    if (focalPx == null || !focalPx.isFinite() || focalPx <= 0.0) return true
    if (w <= 0 || h <= 0) return true
    return try {
      val da = EditMath.estimateAspect(coarse, w, h, focalPx) ?: return true
      val db = EditMath.estimateAspect(refined, w, h, focalPx) ?: return true
      val a = EditMath.snapAspect(da)
      val b = EditMath.snapAspect(db)
      // Only a snapped-to-paper change vetoes: unsnapped aspects carry
      // no paper opinion.
      if (abs(da - a) / a > EditMath.SNAP_TOLERANCE) return true
      if (abs(db - b) / b > EditMath.SNAP_TOLERANCE) return true
      a == b
    } catch (_: Exception) {
      true
    }
  }

  /**
   * R9b: how many trim sides sit at the measurement cap. Three or four
   * sides pinned at 8 % means the bands never found clean paper (dark
   * desk all around), so the trim is a measurement failure, not a fix.
   */
  fun sidesAtCap(trim: CropFractions): Int {
    var n = 0
    if (trim.left >= TRIM_MAX_FRACTION - 1e-9) n++
    if (trim.top >= TRIM_MAX_FRACTION - 1e-9) n++
    if (trim.right >= TRIM_MAX_FRACTION - 1e-9) n++
    if (trim.bottom >= TRIM_MAX_FRACTION - 1e-9) n++
    return n
  }

  /**
   * R9b: true when the trim removes at least [TRIM_MIN_SIGNIFICANT_AREA]
   * of the frame. Anything smaller is noise and reports as no correction.
   */
  fun isSignificantTrim(trim: CropFractions): Boolean {
    if (trim.isZero()) return false
    if (trim.left < 0.0 || trim.top < 0.0 || trim.right < 0.0 || trim.bottom < 0.0) return false
    val keptW = 1.0 - trim.left - trim.right
    val keptH = 1.0 - trim.top - trim.bottom
    if (keptW <= 0.0 || keptH <= 0.0) return true
    return (1.0 - keptW * keptH) >= TRIM_MIN_SIGNIFICANT_AREA
  }

  /**
   * T22 S5-S6 (D8): the deskew measurement with its diagnostics.
   * [degrees] is the CORRECTION to apply as `straightenDegrees`
   * (opposite sign of the detected tilt), 0 when the peak is not sharp,
   * below half a degree, or the image has no usable text mass.
   * [peakRatio] is best-variance over median-variance on the deciding
   * sweep (0 when no sweep ran); [darkFraction] is the Otsu dark share
   * that gated the text mass. Pure data, never throws by itself.
   */
  data class SkewEstimate(
    val degrees: Double,
    val peakRatio: Double,
    val darkFraction: Double
  )

  /** Deskew point field: dark-pixel coordinates over the shared bins. */
  private class SkewField(
    val xs: List<Int>,
    val ys: List<Int>,
    val lo: Int,
    val bins: Int,
    val darkFraction: Double,
    val usable: Boolean,
    val w: Int = 0,
    val h: Int = 0
  )

  /**
   * T22 S5: clockwise rotation of normalized quad corners with the
   * [rotateWarped] index maps, returned normalized in the rotated frame.
   * Used to carry a straighten mask (classic/DQ quad) into the upright
   * frame the residual is measured on. Never throws.
   */
  internal fun rotateQuadPoints(
    quad: List<EditMath.NPoint>,
    w: Int,
    h: Int,
    rotation: Int
  ): List<EditMath.NPoint>? {
    try {
      if (quad.size != 4 || w <= 0 || h <= 0) return null
      val rot = ((rotation % 360) + 360) % 360
      val (nw, nh) = if (rot == 90 || rot == 270) Pair(h, w) else Pair(w, h)
      if (nw <= 1 || nh <= 1) return null
      return quad.map { p ->
        val x = p.x * (w - 1)
        val y = p.y * (h - 1)
        val (rx, ry) = when (rot) {
          0 -> Pair(x, y)
          180 -> Pair(w - 1 - x, h - 1 - y)
          90 -> Pair(h - 1 - y, x)
          270 -> Pair(y, w - 1 - x)
          else -> return null
        }
        EditMath.NPoint(rx / (nw - 1), ry / (nh - 1))
      }
    } catch (_: Exception) {
      return null
    }
  }

  /**
   * T22 S5: Otsu threshold over the masked population only (stride-4
   * subsample of the inside-mask pixels; Otsu needs mass, not density).
   * Returns 128.0 when nothing usable was seen (the field then reads
   * unusable downstream). Never throws.
   */
  private fun maskedOtsu(
    gray: IntArray,
    w: Int,
    h: Int,
    mask: List<EditMath.NPoint>
  ): Double {
    try {
      val hist = IntArray(256)
      var n = 0L
      var i = 0
      val step = 4
      while (i < w * h) {
        val nx = (i % w).toDouble() / (w - 1)
        val ny = (i / w).toDouble() / (h - 1)
        if (quadContains(mask, EditMath.NPoint(nx, ny))) {
          hist[gray[i].coerceIn(0, 255)]++
          n++
        }
        i += step
      }
      if (n == 0L) return 128.0
      val total = n.toDouble()
      var sumAll = 0.0
      for (b in 0 until 256) sumAll += b * hist[b]
      var sumB = 0.0
      var wB = 0.0
      var bestVar = -1.0
      var thresh = 128
      for (b in 0 until 256) {
        wB += hist[b]
        if (wB == 0.0) continue
        val wF = total - wB
        if (wF == 0.0) break
        sumB += b * hist[b]
        val mB = sumB / wB
        val mF = (sumAll - sumB) / wF
        val between = wB * wF * (mB - mF) * (mB - mF)
        if (between > bestVar) {
          bestVar = between
          thresh = b
        }
      }
      return thresh.toDouble()
    } catch (_: Exception) {
      return 128.0
    }
  }

  /**
   * Shared Otsu dark-pixel extraction for the deskew sweeps (the exact
   * S9b sampling: every stride-th pixel, stride = pixels/150_000).
   * Never throws: any failure (or too-small input) yields an unusable
   * field with the measured fraction (0 when nothing was measured).
   */
  private fun skewField(
    pixels: IntArray,
    w: Int,
    h: Int,
    mask: List<EditMath.NPoint>? = null
  ): SkewField {
    try {
      if (w < 40 || h < 40 || pixels.size < w * h) return SkewField(emptyList(), emptyList(), 0, 0, 0.0, false)
      // T22 S5 page mask (normalized quad in this frame): only dark
      // pixels inside the page count, so desk texture never outvotes
      // tilted page text. A malformed mask matches nothing and the field
      // reads unusable (safe abstain), never a false angle.
      val useMask = mask != null && mask.size == 4 && mask.all { it.x.isFinite() && it.y.isFinite() }
      val gray = CornerDetect.toGrayscale(pixels, w, h)
      // The binarization threshold adapts to the measured population:
      // a global Otsu over frame + dark desk lands below bright page
      // ink, hiding the text and leaving stray-pixel noise whose sweep
      // argmax is a lottery. Inside a mask the histogram is the page
      // itself, so text reads dark. Unmasked keeps the legacy global
      // Otsu exactly (page-path behavior unchanged).
      val thresh = if (useMask) {
        maskedOtsu(gray, w, h, mask!!)
      } else {
        otsuThreshold(gray)
      }
      val stride = maxOf(1, (w * h) / 150_000)
      val xs = mutableListOf<Int>()
      val ys = mutableListOf<Int>()
      var i = 0
      var dark = 0
      var total = 0
      while (i < w * h) {
        if (useMask) {
          val nx = (i % w).toDouble() / (w - 1)
          val ny = (i / w).toDouble() / (h - 1)
          if (!quadContains(mask!!, EditMath.NPoint(nx, ny))) {
            i += stride
            continue
          }
        }
        total++
        if (gray[i] <= thresh) {
          dark++
          xs.add(i % w)
          ys.add(i / w)
        }
        i += stride
      }
      if (total == 0) return SkewField(emptyList(), emptyList(), 0, 0, 0.0, false)
      val frac = dark.toDouble() / total
      // Blank (no text) or solid (no paper): no profile to read.
      if (frac < 0.005 || frac > 0.6 || xs.isEmpty()) {
        return SkewField(emptyList(), emptyList(), 0, 0, frac, false)
      }
      val lo = -w
      val hi = h + w
      val bins = hi - lo
      if (bins <= 0) return SkewField(emptyList(), emptyList(), 0, 0, frac, false)
      return SkewField(xs, ys, lo, bins, frac, true, w, h)
    } catch (_: Exception) {
      return SkewField(emptyList(), emptyList(), 0, 0, 0.0, false)
    }
  }

  /**
   * One projection-profile variance sweep over [from]..[to] in [step]
   * increments (the S9b measure: horizontal-profile variance over the
   * dark pixels). Returns (bestDeg, bestVar, medianVar); bestDeg is NaN
   * when interrupted so the caller abstains. [hist] is scratch.
   */
  /** One projection-profile variance sweep; carries the full spectrum
   * for the prominence veto ([secondBest]). Never throws (NaN best on
   * interruption so the caller abstains). */
  private class SweepResult(
    val best: Double,
    val bestVar: Double,
    val median: Double,
    val vars: DoubleArray,
    val from: Double,
    val step: Double
  )
  private fun sweepRange(
    xs: List<Int>,
    ys: List<Int>,
    lo: Int,
    bins: Int,
    hist: IntArray,
    from: Double,
    to: Double,
    step: Double
  ): SweepResult {
    val count = ((to - from) / step).toInt() + 1
    val vars = DoubleArray(count)
    for (s in 0 until count) {
      if (interrupted()) return SweepResult(Double.NaN, 0.0, 0.0, vars, from, step)
      val deg = from + s * step
      val rad = Math.toRadians(deg)
      val c = cos(rad)
      val sn = sin(rad)
      hist.fill(0)
      for (k in xs.indices) {
        val yp = (ys[k] * c - xs[k] * sn).toInt() - lo
        if (yp in 0 until bins) hist[yp]++
      }
      vars[s] = variance(hist)
    }
    var best = 0
    for (s in 1 until count) if (vars[s] > vars[best]) best = s
    val sorted = vars.sorted()
    return SweepResult(from + best * step, vars[best], sorted[sorted.size / 2], vars, from, step)
  }

  /**
   * T22 S6: peak-prominence veto on the full ±30° spectrum. A single
   * concentrated diagonal (paper crease, shadow edge, show-through
   * stroke) can outpeak real text, so a lone argmax is not enough: the
   * best outside ±[DESKEW_PROMINENCE_EXCLUDE] must stay below
   * max([gate], half the best ratio), or be the same broad peak (no
   * deep valley between: the minimum in between reaches 90% of the
   * smaller). A deep valley means a genuinely different tilt family
   * (spread pages, page vs artifact), where no single correction is
   * right — veto. Returns true when the peak stands (near-)alone.
   * Never throws.
   */
  private fun peakStandsAloneWide(
    f: SkewField,
    hist: IntArray,
    bestDeg: Double,
    bestRatio: Double,
    gate: Double,
    split: Double
  ): Boolean {
    try {
      if (!bestDeg.isFinite() || !(bestRatio > 0.0)) return false
      val r = sweepRange(f.xs, f.ys, f.lo, f.bins, hist, -30.0, 30.0, DESKEW_STEP_DEGREES)
      if (!r.best.isFinite() || !(r.median > 0.0)) return true
      if (r.bestVar < gate * r.median) return true
      if (abs(r.best - bestDeg) > split) return true
      // All veto quantities below come from this same sweep.
      var bestIdx = 0
      for (s in 1 until r.vars.size) if (r.vars[s] > r.vars[bestIdx]) bestIdx = s
      var second = Double.NEGATIVE_INFINITY
      var secondIdx = -1
      for (s in r.vars.indices) {
        val deg = r.from + s * r.step
        if (abs(deg - bestDeg) <= DESKEW_PROMINENCE_EXCLUDE) continue
        if (r.vars[s] > second) {
          second = r.vars[s]
          secondIdx = s
        }
      }
      if (secondIdx < 0 || !second.isFinite() || !(second > 0.0)) return true
      val r1 = r.bestVar / r.median
      if (second < maxOf(gate, 0.5 * r1) * r.median) return true
      val secondDeg = r.from + secondIdx * r.step
      if (abs(secondDeg - bestDeg) <= split) return true
      var valley = Double.POSITIVE_INFINITY
      for (s in (minOf(bestIdx, secondIdx) + 1) until maxOf(bestIdx, secondIdx)) {
        if (r.vars[s] < valley) valley = r.vars[s]
      }
      if (valley >= 0.9 * minOf(r.bestVar, second)) return true
      return false
    } catch (_: Exception) {
      return false
    }
  }




  /**
   * S9b deskew: binarize (Otsu), then sweep -15...+15° maximizing the
   * horizontal projection-profile variance over the dark (text) pixels.
   * See [estimateSkew] for the angle contract; this variant additionally
   * reports the deciding peak ratio and the text mass.
   *
   * Coarse-to-fine: a 2° sweep over the full range finds the peak
   * neighbourhood (16 evaluations on the legacy 0.5° lattice), then a
   * 0.5° refine within ±2.5° of the coarse peak locates it exactly.
   * The refine lattice coincides with the legacy sweep lattice, so a
   * peak inside the window resolves to the identical angle at ~40% of
   * the projection cost. Two fallbacks run the exact legacy full sweep
   * instead: a refine winner on the window edge (the true peak may lie
   * outside), and a coarse gate ratio within ±0.03 of the sharpness
   * threshold (the 16-sample median could disagree with the legacy
   * 61-sample median right at the gate).
   */
  fun estimateSkewDetailed(pixels: IntArray, w: Int, h: Int): SkewEstimate {
    val f = skewField(pixels, w, h)
    if (!f.usable) return SkewEstimate(0.0, 0.0, f.darkFraction)
    try {
      val xs = f.xs
      val ys = f.ys
      val lo = f.lo
      val bins = f.bins
      // One histogram buffer reused across angles (fill instead of
      // alloc): identical counts, no per-step allocation.
      val hist = IntArray(bins)
      fun varAt(deg: Double): Double {
        val rad = Math.toRadians(deg)
        val c = cos(rad)
        val sn = sin(rad)
        hist.fill(0)
        for (k in xs.indices) {
          val yp = (ys[k] * c - xs[k] * sn).toInt() - lo
          if (yp in 0 until bins) hist[yp]++
        }
        return variance(hist)
      }
      val coarseStep = 2.0
      val coarseCount = (2 * DESKEW_MAX_DEGREES / coarseStep).toInt() + 1
      val coarseVars = DoubleArray(coarseCount)
      for (s in 0 until coarseCount) {
        if (interrupted()) return SkewEstimate(0.0, 0.0, f.darkFraction)
        coarseVars[s] = varAt(-DESKEW_MAX_DEGREES + s * coarseStep)
      }
      var coarseBest = 0
      for (s in 1 until coarseCount) if (coarseVars[s] > coarseVars[coarseBest]) coarseBest = s
      val sorted = coarseVars.sorted()
      val median = sorted[sorted.size / 2]
      if (!(median > 0.0)) return SkewEstimate(0.0, 0.0, f.darkFraction)
      val coarseRatio = coarseVars[coarseBest] / median
      if (coarseRatio >= DESKEW_MIN_PEAK_RATIO - 0.03 &&
        coarseRatio < DESKEW_MIN_PEAK_RATIO + 0.03
      ) {
        return fullSweepDetailed(f)
      }
      if (coarseRatio < DESKEW_MIN_PEAK_RATIO) return SkewEstimate(0.0, coarseRatio, f.darkFraction)
      val coarseBestDeg = -DESKEW_MAX_DEGREES + coarseBest * coarseStep
      val refineRadius = 2.5
      var r0 = coarseBestDeg - refineRadius
      var r1 = coarseBestDeg + refineRadius
      if (r0 < -DESKEW_MAX_DEGREES) r0 = -DESKEW_MAX_DEGREES
      if (r1 > DESKEW_MAX_DEGREES) r1 = DESKEW_MAX_DEGREES
      // Integer lattice walk: deg = -15 + k * 0.5, the legacy angles.
      val kMin = kotlin.math.ceil((r0 + DESKEW_MAX_DEGREES) / DESKEW_STEP_DEGREES).toInt()
      val kMax = kotlin.math.floor((r1 + DESKEW_MAX_DEGREES) / DESKEW_STEP_DEGREES).toInt()
      var bestDeg = coarseBestDeg
      var bestVar = coarseVars[coarseBest]
      var bestK = -1
      for (k in kMin..kMax) {
        if (interrupted()) return SkewEstimate(0.0, 0.0, f.darkFraction)
        val deg = -DESKEW_MAX_DEGREES + k * DESKEW_STEP_DEGREES
        if (deg == coarseBestDeg) continue
        val v = varAt(deg)
        if (v > bestVar) {
          bestVar = v
          bestDeg = deg
          bestK = k
        }
      }
      // A winner on the window edge may hide a taller peak outside:
      // rerun the exact legacy sweep (same lattice, same gate). The
      // same holds at the ±15° range edge, where the window was
      // clipped and the coarse lattice cannot bracket the peak.
      if (bestK == kMin && r0 > -DESKEW_MAX_DEGREES ||
        bestK == kMax && r1 < DESKEW_MAX_DEGREES ||
        bestDeg <= -DESKEW_MAX_DEGREES || bestDeg >= DESKEW_MAX_DEGREES
      ) {
        return fullSweepDetailed(f)
      }
      if (bestVar < DESKEW_MIN_PEAK_RATIO * median) return SkewEstimate(0.0, bestVar / median, f.darkFraction)
      if (abs(bestDeg) < DESKEW_MIN_DEGREES) return SkewEstimate(0.0, bestVar / median, f.darkFraction)
      // The sweep finds the tilt; the correction straightens it back.
      return SkewEstimate(-bestDeg, bestVar / median, f.darkFraction)
    } catch (_: Exception) {
      return SkewEstimate(0.0, 0.0, f.darkFraction)
    }
  }

  /**
   * Exact legacy deskew: the full -15...+15° sweep in 0.5° steps with
   * its own 61-sample median gate. Runs only on the rare near-gate and
   * window-edge fallbacks above, so its cost stays off the hot path.
   * Same angles as the historical [estimateSkewFull], plus diagnostics.
   */
  private fun fullSweepDetailed(f: SkewField): SkewEstimate {
    try {
      val hist = IntArray(f.bins)
      val r = sweepRange(
        f.xs, f.ys, f.lo, f.bins, hist,
        -DESKEW_MAX_DEGREES, DESKEW_MAX_DEGREES, DESKEW_STEP_DEGREES
      )
      if (!r.best.isFinite() || !(r.median > 0.0)) return SkewEstimate(0.0, 0.0, f.darkFraction)
      if (r.bestVar < DESKEW_MIN_PEAK_RATIO * r.median) return SkewEstimate(0.0, r.bestVar / r.median, f.darkFraction)
      if (abs(r.best) < DESKEW_MIN_DEGREES) return SkewEstimate(0.0, r.bestVar / r.median, f.darkFraction)
      return SkewEstimate(-r.best, r.bestVar / r.median, f.darkFraction)
    } catch (_: Exception) {
      return SkewEstimate(0.0, 0.0, f.darkFraction)
    }
  }

  /**
   * S9b deskew angle: the CORRECTION to apply as `straightenDegrees`
   * (opposite sign of the detected tilt), or 0 when the peak is not sharp
   * ([DESKEW_MIN_PEAK_RATIO] over the median), below half a degree, or
   * the image has no usable text mass. Identical lattice and gates as
   * the historical sweep (see [estimateSkewDetailed]); only the
   * diagnostics travel separately there.
   */
  fun estimateSkew(pixels: IntArray, w: Int, h: Int): Double {
    return try {
      estimateSkewDetailed(pixels, w, h).degrees
    } catch (_: Exception) {
      0.0
    }
  }

  /**
   * T22 S5: fine second-stage deskew for tilts the coarse stage abstains
   * on. Narrow ±[DESKEW_FINE_MAX_DEGREES] range (the input is already
   * roughly rectified or upright), [DESKEW_FINE_STEP_DEGREES] steps, lower
   * peak gate [DESKEW_FINE_MIN_PEAK_RATIO] — but the lower gate only fires
   * with consensus vetoes: the wide-range prominence veto (no genuinely
   * different tilt family outside ±[DESKEW_PROMINENCE_EXCLUDE]) and the
   * 4x4 block consensus (each populated block must agree within
   * [DESKEW_FINE_MAX_HALF_SPLIT], see [blockConfirm]). Disagreeing blocks
   * (spread/curve signature: each page side tilts its own way) veto the
   * correction. The range edge vetoes too (a true tilt beyond ±5° belongs
   * to the coarse stage, which already abstained). Returns the CORRECTION
   * like [estimateSkewDetailed]. Never throws.
   */
  fun estimateSkewFine(pixels: IntArray, w: Int, h: Int): SkewEstimate {
    return try {
      val f = skewField(pixels, w, h, null)
      if (!f.usable) return SkewEstimate(0.0, 0.0, f.darkFraction)
      fineOnField(f, h, IntArray(f.bins))
    } catch (_: Exception) {
      SkewEstimate(0.0, 0.0, 0.0)
    }
  }

  /**
   * T22 S5: the page/frame straightening measurement: the coarse sweep
   * first (historical angles), the fine sweep only on coarse abstain. A
   * fired coarse angle is never second-guessed. Returns the correction
   * with the producing stage ([STRAIGHTEN_METHOD_NONE] when 0).
   * Never throws.
   */
  /**
   * T22 S5-S6: page/frame straightening without a mask: the coarse sweep
   * first (historical angles), the fine sweep only on coarse abstain
   * AND on a full-page-plausible input ([pageCoverage], fraction of the
   * frame): a partial quad (text-block lock, single page of a spread)
   * would measure one page side and derotate the whole output by it.
   * Never throws.
   */
  fun estimateStraighten(
    pixels: IntArray,
    w: Int,
    h: Int,
    pageCoverage: Double = 1.0
  ): Pair<Double, String> {
    return try {
      val coarse = estimateSkewDetailed(pixels, w, h)
      if (coarse.degrees != 0.0) return Pair(coarse.degrees, STRAIGHTEN_METHOD_PROJECTION)
      if (pageCoverage < STRAIGHTEN_MASK_MIN_COVERAGE) return Pair(0.0, STRAIGHTEN_METHOD_NONE)
      val fine = estimateSkewFine(pixels, w, h)
      if (fine.degrees != 0.0) return Pair(fine.degrees, STRAIGHTEN_METHOD_PROJECTION_FINE)
      Pair(0.0, STRAIGHTEN_METHOD_NONE)
    } catch (_: Exception) {
      Pair(0.0, STRAIGHTEN_METHOD_NONE)
    }
  }

  /**
   * T22 S5: wide ±30°/0.5° deskew for the full-frame path, where
   * hand-held rolls exceed the coarse range. Same 1.25 peak gate, plus
   * block consensus and wide-range prominence vetoes (a single tilted
   * band or diagonal on clutter must not straighten the frame).
   * Range-edge bests are kept (a 32° tilt corrected by 30 still
   * improves), like the coarse stage. Returns the CORRECTION like
   * [estimateSkewDetailed]. Never throws.
   */
  fun estimateSkewWide(pixels: IntArray, w: Int, h: Int): SkewEstimate {
    return try {
      val f = skewField(pixels, w, h, null)
      if (!f.usable) return SkewEstimate(0.0, 0.0, f.darkFraction)
      wideOnField(f, h, IntArray(f.bins))
    } catch (_: Exception) {
      SkewEstimate(0.0, 0.0, 0.0)
    }
  }


  /**
   * T22 S5: block consensus shared by the masked coarse, wide and fine
   * stages. A global argmax can be hijacked by a single concentrated
   * diagonal (paper crease, show-through stroke, halftone corner): its
   * points collapse into one bin and every half-split still agrees, so
   * halves cannot veto it. A 4x4 grid can: each populated block
   * (>= max(100, 1%) of the points) sweeps the same range and votes its
   * best when its own ratio reaches [blockGate]. The correction applies
   * only with >= 6 votes, the vote median within [split] of [bestDeg]
   * and >= 60% of the votes within [split]. Uniform page text votes
   * everywhere and passes; a localized artifact or a spread/curve
   * (sides tilt their own ways) cannot assemble a consensus. A sparse
   * field (too few voting blocks) abstains. Never throws.
   */
  private fun blockConfirm(
    f: SkewField,
    hist: IntArray,
    bestDeg: Double,
    from: Double,
    to: Double,
    split: Double,
    blockGate: Double
  ): Boolean {
    try {
      val n = f.xs.size.toDouble()
      if (!(n > 0.0) || f.w <= 0 || f.h <= 0) return false
      val step = if (to - from > 10.0) DESKEW_STEP_DEGREES else DESKEW_FINE_STEP_DEGREES
      val minPts = maxOf(100.0, 0.01 * n)
      val votes = mutableListOf<Double>()
      for (gy in 0 until 4) {
        for (gx in 0 until 4) {
          val x0 = gx * f.w / 4
          val x1 = (gx + 1) * f.w / 4
          val y0 = gy * f.h / 4
          val y1 = (gy + 1) * f.h / 4
          val bxs = mutableListOf<Int>()
          val bys = mutableListOf<Int>()
          for (j in f.xs.indices) {
            if (f.xs[j] >= x0 && f.xs[j] < x1 && f.ys[j] >= y0 && f.ys[j] < y1) {
              bxs.add(f.xs[j])
              bys.add(f.ys[j])
            }
          }
          if (bxs.size < minPts) continue
          val b = sweepRange(bxs, bys, f.lo, f.bins, hist, from, to, step)
          if (!b.best.isFinite() || !(b.median > 0.0)) continue
          if (b.bestVar < blockGate * b.median) continue
          votes.add(b.best)
        }
      }
      if (votes.size < 6) return false
      val sorted = votes.sorted()
      val median = if (sorted.size % 2 == 1) sorted[sorted.size / 2]
        else (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2.0
      if (abs(median - bestDeg) > split) return false
      val near = votes.count { abs(it - bestDeg) <= split }
      return near * 1.0 / votes.size >= 0.6
    } catch (_: Exception) {
      return false
    }
  }

  /**
   * T22 S5: frame-path straightening on one field (masked or whole
   * frame): wide first (its ±30° lattice covers the coarse range with
   * the same gate and stricter vetoes), then coarse, then fine. The
   * legacy staged coarse stays exclusive to the page path. Never throws.
   */
  fun estimateStraightenMasked(
    pixels: IntArray,
    w: Int,
    h: Int,
    mask: List<EditMath.NPoint>?,
    wide: Boolean
  ): Pair<Double, String> {
    return try {
      val f = skewField(pixels, w, h, mask)
      if (!f.usable) return Pair(0.0, STRAIGHTEN_METHOD_NONE)
      val hist = IntArray(f.bins)
      if (wide) {
        val wideEst = wideOnField(f, h, hist)
        if (wideEst.degrees != 0.0) return Pair(wideEst.degrees, STRAIGHTEN_METHOD_PROJECTION_WIDE)
      }
      val coarse = coarseOnField(f, h, hist)
      if (coarse.degrees != 0.0) return Pair(coarse.degrees, STRAIGHTEN_METHOD_PROJECTION)
      val fine = fineOnField(f, h, hist)
      if (fine.degrees != 0.0) return Pair(fine.degrees, STRAIGHTEN_METHOD_PROJECTION_FINE)
      Pair(0.0, STRAIGHTEN_METHOD_NONE)
    } catch (_: Exception) {
      Pair(0.0, STRAIGHTEN_METHOD_NONE)
    }
  }

  /**
   * T22 S5: plain ±15°/0.5° sweep on an extracted field (masked or
   * unmasked frame only; the page path keeps the legacy staged sweep).
   * Same block-consensus and prominence vetoes as the wide stage.
   * Never throws.
   */
  private fun coarseOnField(f: SkewField, h: Int, hist: IntArray): SkewEstimate {
    try {
      val r = sweepRange(
        f.xs, f.ys, f.lo, f.bins, hist,
        -DESKEW_MAX_DEGREES, DESKEW_MAX_DEGREES, DESKEW_STEP_DEGREES
      )
      if (!r.best.isFinite() || !(r.median > 0.0)) return SkewEstimate(0.0, 0.0, f.darkFraction)
      val ratio = r.bestVar / r.median
      if (ratio < DESKEW_MIN_PEAK_RATIO) return SkewEstimate(0.0, ratio, f.darkFraction)
      if (abs(r.best) < DESKEW_MIN_DEGREES) return SkewEstimate(0.0, ratio, f.darkFraction)
      if (!peakStandsAloneWide(f, hist, r.best, ratio, DESKEW_MIN_PEAK_RATIO, 1.0)) {
        return SkewEstimate(0.0, ratio, f.darkFraction)
      }
      if (!blockConfirm(f, hist, r.best, -DESKEW_MAX_DEGREES, DESKEW_MAX_DEGREES, 1.0, 1.10)) {
        return SkewEstimate(0.0, ratio, f.darkFraction)
      }
      return SkewEstimate(-r.best, ratio, f.darkFraction)
    } catch (_: Exception) {
      return SkewEstimate(0.0, 0.0, f.darkFraction)
    }
  }

  /**
   * T22 S5: wide stage on an extracted field (shared by the masked and
   * unmasked paths). Never throws.
   */
  private fun wideOnField(f: SkewField, h: Int, hist: IntArray): SkewEstimate {
    try {
      val r = sweepRange(
        f.xs, f.ys, f.lo, f.bins, hist, -30.0, 30.0, DESKEW_STEP_DEGREES
      )
      if (!r.best.isFinite() || !(r.median > 0.0)) return SkewEstimate(0.0, 0.0, f.darkFraction)
      val ratio = r.bestVar / r.median
      if (ratio < DESKEW_MIN_PEAK_RATIO) return SkewEstimate(0.0, ratio, f.darkFraction)
      if (abs(r.best) < DESKEW_MIN_DEGREES) return SkewEstimate(0.0, ratio, f.darkFraction)
      if (!peakStandsAloneWide(f, hist, r.best, ratio, DESKEW_MIN_PEAK_RATIO, 1.0)) {
        return SkewEstimate(0.0, ratio, f.darkFraction)
      }
      if (!blockConfirm(f, hist, r.best, -30.0, 30.0, 1.0, 1.10)) {
        return SkewEstimate(0.0, ratio, f.darkFraction)
      }
      return SkewEstimate(-r.best, ratio, f.darkFraction)
    } catch (_: Exception) {
      return SkewEstimate(0.0, 0.0, f.darkFraction)
    }
  }

  /**
   * T22 S5: fine stage on an extracted field (shared by the masked and
   * unmasked paths). Same gates as [estimateSkewFine]. Never throws.
   */
  private fun fineOnField(f: SkewField, h: Int, hist: IntArray): SkewEstimate {
    try {
      val r = sweepRange(
        f.xs, f.ys, f.lo, f.bins, hist,
        -DESKEW_FINE_MAX_DEGREES, DESKEW_FINE_MAX_DEGREES, DESKEW_FINE_STEP_DEGREES
      )
      if (!r.best.isFinite() || !(r.median > 0.0)) return SkewEstimate(0.0, 0.0, f.darkFraction)
      val ratio = r.bestVar / r.median
      if (ratio < DESKEW_FINE_MIN_PEAK_RATIO) return SkewEstimate(0.0, ratio, f.darkFraction)
      if (abs(r.best) < DESKEW_MIN_DEGREES) return SkewEstimate(0.0, ratio, f.darkFraction)
      if (r.best <= -DESKEW_FINE_MAX_DEGREES || r.best >= DESKEW_FINE_MAX_DEGREES) {
        return SkewEstimate(0.0, ratio, f.darkFraction)
      }
      if (!peakStandsAloneWide(f, hist, r.best, ratio, DESKEW_FINE_MIN_PEAK_RATIO, DESKEW_FINE_MAX_HALF_SPLIT)) {
        return SkewEstimate(0.0, ratio, f.darkFraction)
      }
      if (!blockConfirm(f, hist, r.best, -DESKEW_FINE_MAX_DEGREES, DESKEW_FINE_MAX_DEGREES, DESKEW_FINE_MAX_HALF_SPLIT, DESKEW_FINE_MIN_HALF_RATIO)) {
        return SkewEstimate(0.0, ratio, f.darkFraction)
      }
      return SkewEstimate(-r.best, ratio, f.darkFraction)
    } catch (_: Exception) {
      return SkewEstimate(0.0, 0.0, f.darkFraction)
    }
  }


  /**
   * S9c margin trim: projection profiles on the (warped) image. Each side
   * trims while its outermost 1 % slices are clearly darker/noisier than
   * the paper (dark-rate >= [TRIM_DARK_RATE_FACTOR]x the interior, or
   * mean luma gap >= [TRIM_MIN_LUMA_GAP]), stopping at the first clean
   * slice and capped at [TRIM_MAX_FRACTION] per side.
   */
  fun estimateTrim(pixels: IntArray, w: Int, h: Int): CropFractions {
    if (w < 40 || h < 40 || pixels.size < w * h) return CropFractions.ZERO
    try {
      val gray = CornerDetect.toGrayscale(pixels, w, h)
      fun lumaAt(x: Int, y: Int): Int = gray[y * w + x]
      // Paper reference: the central half of the image.
      var sum = 0L
      var dark = 0
      var n = 0
      for (y in h / 4 until (3 * h / 4)) {
        for (x in w / 4 until (3 * w / 4)) {
          val v = lumaAt(x, y)
          sum += v
          if (v <= TRIM_DARK_LUMA) dark++
          n++
        }
      }
      if (n == 0) return CropFractions.ZERO
      val interiorMean = sum.toDouble() / n
      val interiorDark = dark.toDouble() / n
      // Mostly dark inside: paper and table are indistinguishable.
      if (interiorMean < TRIM_DARK_LUMA || interiorDark > 0.5) return CropFractions.ZERO
      val rateFloor = maxOf(TRIM_DARK_RATE_FACTOR * maxOf(interiorDark, 0.01), interiorDark + 0.03)
      fun sliceStats(x0: Int, y0: Int, x1: Int, y1: Int): Pair<Double, Double> {
        var s = 0L
        var d = 0
        var c = 0
        for (y in y0 until y1) {
          for (x in x0 until x1) {
            val v = lumaAt(x, y)
            s += v
            if (v <= TRIM_DARK_LUMA) d++
            c++
          }
        }
        if (c == 0) return Pair(0.0, 255.0)
        return Pair(d.toDouble() / c, s.toDouble() / c)
      }
      // One side scan over an explicit window. A dark band on one side
      // pollutes the full-length slices of the perpendicular sides
      // (its corner rows/columns raise their dark-rate), so the caller
      // scans left/right first, then top/bottom inside the remaining
      // width, then left/right again inside the remaining height.
      fun sideTrim(side: Int, x0: Int, y0: Int, x1: Int, y1: Int): Double {
        // side: 0 left, 1 top, 2 right, 3 bottom.
        val steps = (TRIM_MAX_FRACTION * 100).toInt()
        val fullW = x1 - x0
        val fullH = y1 - y0
        if (fullW <= 0 || fullH <= 0) return 0.0
        for (k in 1..steps) {
          val (sx0, sy0, sx1, sy1) = when (side) {
            0 -> Quadruple(x0 + (k - 1) * fullW / 100, y0, x0 + k * fullW / 100, y1)
            1 -> Quadruple(x0, y0 + (k - 1) * fullH / 100, x1, y0 + k * fullH / 100)
            2 -> Quadruple(x1 - k * fullW / 100, y0, x1 - (k - 1) * fullW / 100, y1)
            else -> Quadruple(x0, y1 - k * fullH / 100, x1, y1 - (k - 1) * fullH / 100)
          }
          val (rate, mean) = sliceStats(sx0, sy0, sx1, sy1)
          // R9b: the band must be background-dark, not just darker than
          // paper. Shadowed paper margins (luma ~140) used to trim and
          // eat into the text; only true background (mean < 120) trims.
          // A text-bearing band is vetoed separately in [correct].
          val clearlyDarker = (rate >= rateFloor || (interiorMean - mean) >= TRIM_MIN_LUMA_GAP) &&
            mean < TRIM_BG_MAX_LUMA
          if (!clearlyDarker) return (k - 1) / 100.0
        }
        return TRIM_MAX_FRACTION
      }
      var left = sideTrim(0, 0, 0, w, h)
      var right = sideTrim(2, 0, 0, w, h)
      val lx = (left * w).roundToInt()
      val rx = w - (right * w).roundToInt()
      val top = sideTrim(1, lx, 0, rx, h)
      val bottom = sideTrim(3, lx, 0, rx, h)
      val ty = (top * h).roundToInt()
      val by = h - (bottom * h).roundToInt()
      left = sideTrim(0, 0, ty, w, by)
      right = sideTrim(2, 0, ty, w, by)
      return CropFractions(left = left, top = top, right = right, bottom = bottom)
    } catch (_: Exception) {
      return CropFractions.ZERO
    }
  }

  /**
   * R9b S9c: zero the trim sides whose warped band carries text (ink
   * dark fraction in [TRIM_TEXT_MIN_DARK, TRIM_TEXT_MAX_DARK]). Uniform
   * dark (background) still trims; text never does.
   */
  fun vetoTextBands(pixels: IntArray, w: Int, h: Int, trim: CropFractions): CropFractions {
    if (trim.isZero()) return trim
    if (w < 8 || h < 8 || pixels.size < w * h) return trim
    try {
      val gray = CornerDetect.toGrayscale(pixels, w, h)
      fun bandDarkFrac(x0: Int, y0: Int, x1: Int, y1: Int): Double {
        val cx0 = x0.coerceIn(0, w)
        val cx1 = x1.coerceIn(0, w)
        val cy0 = y0.coerceIn(0, h)
        val cy1 = y1.coerceIn(0, h)
        if (cx1 <= cx0 || cy1 <= cy0) return 0.0
        var dark = 0L
        var n = 0L
        var y = cy0
        while (y < cy1) {
          var x = cx0
          while (x < cx1) {
            if (gray[y * w + x] <= TRIM_DARK_LUMA) dark++
            n++
            x += 2
          }
          y += 2
        }
        if (n == 0L) return 0.0
        return dark.toDouble() / n
      }
      fun hasText(frac: Double): Boolean = frac >= TRIM_TEXT_MIN_DARK && frac <= TRIM_TEXT_MAX_DARK
      var left = trim.left
      var top = trim.top
      var right = trim.right
      var bottom = trim.bottom
      if (left > 0.0 && hasText(bandDarkFrac(0, 0, (left * w).roundToInt(), h))) left = 0.0
      if (right > 0.0 && hasText(bandDarkFrac(w - (right * w).roundToInt(), 0, w, h))) right = 0.0
      if (top > 0.0 && hasText(bandDarkFrac(0, 0, w, (top * h).roundToInt()))) top = 0.0
      if (bottom > 0.0 && hasText(bandDarkFrac(0, h - (bottom * h).roundToInt(), w, h))) bottom = 0.0
      return CropFractions(left, top, right, bottom)
    } catch (_: Exception) {
      return trim
    }
  }

  /**
   * Perspective warp of `quad` into an upright image (nearest neighbor,
   * long edge capped at [maxLongEdge]). Null when the quad is
   * degenerate. Corner-exact: output corners sample the quad corners.
   * R9c S9a: [focalPx] sizes the output through the known-f aspect
   * (null keeps the unknown-f path). R9e: the orientation stage warps
   * at [PageOrientation.ORIENTATION_LONG_EDGE] so the ascender vote
   * sees real stroke detail.
   */
  fun warpQuad(
    pixels: IntArray,
    w: Int,
    h: Int,
    quad: List<EditMath.NPoint>,
    focalPx: Double? = null,
    maxLongEdge: Int = MEASURE_LONG_EDGE,
    /**
     * T26 S5/S6: enables the aspect guard in the output sizing. The
     * page path passes `cornerSource != "none"` (model-path quads
     * only); orientation-only and classic warps keep legacy sizing.
     */
    guardAspect: Boolean = true
  ): Warped? {
    try {
      if (quad.size != 4 || w <= 0 || h <= 0 || pixels.size < w * h) return null
      if (!EditMath.isValidQuad(quad)) return null
      val (tw0, th0) = EditMath.quadTargetSize(quad, w, h, focalPx, ImageEdit.MAX_PIXELS, guardAspect)
      if (tw0 <= 0 || th0 <= 0) return null
      val longest = maxOf(tw0, th0)
      val cap = if (maxLongEdge > 0) maxLongEdge else MEASURE_LONG_EDGE
      val scale = if (longest > cap) cap.toDouble() / longest else 1.0
      val tw = maxOf(1, (tw0 * scale).roundToInt())
      val th = maxOf(1, (th0 * scale).roundToInt())
      if (tw.toLong() * th > 4_000_000L) return null
      // A 1 px side cannot carry a projection profile; degenerate.
      if (tw < 2 || th < 2) return null
      val srcPx = DoubleArray(8)
      for (idx in 0 until 4) {
        srcPx[idx * 2] = quad[idx].x * (w - 1)
        srcPx[idx * 2 + 1] = quad[idx].y * (h - 1)
      }
      val mat = solveHomography(tw.toDouble(), th.toDouble(), srcPx) ?: return null
      val out = IntArray(tw * th)
      for (y in 0 until th) {
        if (y % 64 == 0 && interrupted()) return null
        for (x in 0 until tw) {
          val denom = mat[6] * x + mat[7] * y + 1.0
          if (!denom.isFinite() || abs(denom) < 1e-9) continue
          val sx = ((mat[0] * x + mat[1] * y + mat[2]) / denom).roundToInt().coerceIn(0, w - 1)
          val sy = ((mat[3] * x + mat[4] * y + mat[5]) / denom).roundToInt().coerceIn(0, h - 1)
          out[y * tw + x] = pixels[sy * w + sx]
        }
      }
      return Warped(out, tw, th)
    } catch (_: Exception) {
      return null
    }
  }

  /**
   * Direct homography output (X, Y) -> source: 4 output corners
   * (0,0)-(W,0)-(W,H)-(0,H) onto the quad pixels, with W = outW - 1
   * and H = outH - 1 so output corners sample the quad corners
   * exactly. 8x8 partial-pivot Gaussian elimination, h33 = 1.
   */
  internal fun solveHomography(
    outW: Double,
    outH: Double,
    srcPx: DoubleArray
  ): DoubleArray? {
    if (srcPx.size != 8) return null
    if (!(outW > 1.0) || !(outH > 1.0)) return null
    val dstX = doubleArrayOf(0.0, outW - 1.0, outW - 1.0, 0.0)
    val dstY = doubleArrayOf(0.0, 0.0, outH - 1.0, outH - 1.0)
    // Augmented 8x9: unknowns h11,h12,h13,h21,h22,h23,h31,h32.
    val a = Array(8) { DoubleArray(9) }
    for (p in 0 until 4) {
      val x = dstX[p]
      val y = dstY[p]
      val xp = srcPx[p * 2]
      val yp = srcPx[p * 2 + 1]
      if (!x.isFinite() || !y.isFinite() || !xp.isFinite() || !yp.isFinite()) return null
      val r0 = a[p * 2]
      r0[0] = -x; r0[1] = -y; r0[2] = -1.0
      r0[6] = xp * x; r0[7] = xp * y; r0[8] = -xp
      val r1 = a[p * 2 + 1]
      r1[3] = -x; r1[4] = -y; r1[5] = -1.0
      r1[6] = yp * x; r1[7] = yp * y; r1[8] = -yp
    }
    for (col in 0 until 8) {
      var pivot = col
      for (row in col + 1 until 8) {
        if (abs(a[row][col]) > abs(a[pivot][col])) pivot = row
      }
      if (abs(a[pivot][col]) < 1e-12) return null
      if (pivot != col) {
        val tmp = a[pivot]
        a[pivot] = a[col]
        a[col] = tmp
      }
      for (row in col + 1 until 8) {
        val factor = a[row][col] / a[col][col]
        if (factor == 0.0) continue
        for (k in col until 9) a[row][k] -= factor * a[col][k]
      }
    }
    val h = DoubleArray(9)
    for (row in 7 downTo 0) {
      var sum = a[row][8]
      for (k in row + 1 until 8) sum -= a[row][k] * h[k]
      if (abs(a[row][row]) < 1e-12) return null
      h[row] = sum / a[row][row]
      if (!h[row].isFinite()) return null
    }
    h[8] = 1.0
    return h
  }

  /** Otsu threshold of a grayscale image (0-255). */
  internal fun otsuThreshold(gray: IntArray): Double {
    val hist = IntArray(256)
    for (v in gray) hist[v.coerceIn(0, 255)]++
    val total = gray.size.toDouble()
    if (total <= 0.0) return 128.0
    var sumAll = 0.0
    for (b in 0 until 256) sumAll += b * hist[b]
    var sumB = 0.0
    var wB = 0.0
    var bestVar = -1.0
    var thresh = 128
    for (b in 0 until 256) {
      wB += hist[b]
      if (wB == 0.0) continue
      val wF = total - wB
      if (wF == 0.0) break
      sumB += b * hist[b]
      val mB = sumB / wB
      val mF = (sumAll - sumB) / wF
      val between = wB * wF * (mB - mF) * (mB - mF)
      if (between > bestVar) {
        bestVar = between
        thresh = b
      }
    }
    return thresh.toDouble()
  }

  private fun variance(hist: IntArray): Double {
    if (hist.isEmpty()) return 0.0
    var sum = 0.0
    for (v in hist) sum += v
    val mean = sum / hist.size
    var acc = 0.0
    for (v in hist) {
      val d = v - mean
      acc += d * d
    }
    return acc / hist.size
  }

  private fun interrupted(): Boolean = Thread.currentThread().isInterrupted

  private data class Quadruple(val first: Int, val second: Int, val third: Int, val fourth: Int)
}
