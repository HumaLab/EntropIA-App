/**
 * T11 S4/S8: Kotlin <-> TS provenance-constant sync.
 *
 * The native side (`AutoCorrect.kt`) is the single source of truth for
 * the agreement-policy gates; the TS side (`auto-correct.ts`) keeps
 * literal copies beside the provenance policy names so the stored
 * `edit_state.processing` stays self-describing. This test reads the
 * Kotlin source AS TEXT (read-only: it never imports or executes it)
 * and asserts the mirrored numbers/strings match. Gates the native
 * side owns but TS never mirrors (full-frame 0.85, HI 0.90, hull
 * outsets 2.4/1.5/0.5, the five CropPolicy presets, classic 0.60) are
 * listed as skipped so a future mirroring updates this file on purpose.
 */

import { readFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { describe, expect, it } from "vitest";

import {
  A7_DEWARP_MARGIN,
  A7_DEWARP_TAU,
  STRAIGHTEN_METHOD_NONE,
  STRAIGHTEN_METHOD_PROJECTION,
  STRAIGHTEN_METHOD_PROJECTION_FINE,
  STRAIGHTEN_METHOD_PROJECTION_WIDE,
  CORNER_MODEL_VERSION,
  CORNER_POLICY_HULL_AGREEMENT,
  CORNER_POLICY_RESCUE,
  CORNER_POLICY_THRESHOLDS,
  CORNER_RESCUE_THRESHOLDS,
  DEWARP_MODEL_VERSION,
  ORIENTATION_POLICY_AGREEMENT,
  ORIENTATION_POLICY_THRESHOLD,
  UVDOC_GATE_THRESHOLDS,
  UVDOC_MAX_SIDE,
} from "./auto-correct";

const KOTLIN_SOURCE = readFileSync(
  resolve(
    dirname(fileURLToPath(import.meta.url)),
    "../../../../plugins/tauri-plugin-capture/android/src/main/java/app/tauri/capture/AutoCorrect.kt",
  ),
  "utf8",
);

/** Read another Kotlin source AS TEXT (same read-only contract). */
function readKotlin(relative: string): string {
  return readFileSync(
    resolve(
      dirname(fileURLToPath(import.meta.url)),
      `../../../../plugins/tauri-plugin-capture/android/src/main/java/app/tauri/capture/${relative}`,
    ),
    "utf8",
  );
}

const UVDOC_GATE_SOURCE = readKotlin("ml/UvDocGate.kt");
const UVDOC_DEWARPER_SOURCE = readKotlin("ml/UvDocDewarper.kt");

/** Extract `const val NAME = <number>` from a given Kotlin source text. */
function kotlinNumberIn(source: string, name: string): number {
  const match = source.match(
    new RegExp(`const val ${name}\\s*=\\s*([0-9]+(?:\\.[0-9]+)?)`),
  );
  if (!match) throw new Error(`Kotlin constant ${name} not found`);
  return Number(match[1]);
}

/** Extract `const val NAME = <number>[f]` from the Kotlin source text. */
function kotlinNumber(name: string): number {
  const match = KOTLIN_SOURCE.match(
    new RegExp(`const val ${name}\\s*=\\s*([0-9]+(?:\\.[0-9]+)?)f?`),
  );
  if (!match) throw new Error(`Kotlin constant ${name} not found`);
  return Number(match[1]);
}

/** Extract `const val NAME = "<string>"` from a given Kotlin source text. */
function kotlinStringIn(source: string, name: string): string {
  const match = source.match(
    new RegExp(`const val ${name}\\s*=\\s*"([^"]+)"`),
  );
  if (!match) throw new Error(`Kotlin string constant ${name} not found`);
  return match[1];
}

/** Extract `const val NAME = "<string>"` from the Kotlin source text. */
function kotlinString(name: string): string {
  const match = KOTLIN_SOURCE.match(
    new RegExp(`const val ${name}\\s*=\\s*"([^"]+)"`),
  );
  if (!match) throw new Error(`Kotlin string constant ${name} not found`);
  return match[1];
}

describe("ml provenance constants stay in sync with AutoCorrect.kt", () => {
  it("orientation agreement threshold mirrors ORIENTATION_NEURAL_THRESHOLD (0.90)", () => {
    expect(kotlinNumber("ORIENTATION_NEURAL_THRESHOLD")).toBeCloseTo(0.9, 6);
    expect(ORIENTATION_POLICY_THRESHOLD).toBeCloseTo(
      kotlinNumber("ORIENTATION_NEURAL_THRESHOLD"),
      6,
    );
    expect(ORIENTATION_POLICY_AGREEMENT).toBe("agreement");
  });

  it("hull-agreement gates mirror CORNER_MODEL_THRESHOLD (0.50) and CORNER_AGREEMENT_IOU (0.80)", () => {
    expect(kotlinNumber("CORNER_MODEL_THRESHOLD")).toBeCloseTo(0.5, 6);
    expect(kotlinNumber("CORNER_AGREEMENT_IOU")).toBeCloseTo(0.8, 6);
    expect(CORNER_POLICY_THRESHOLDS.modelConfidence).toBeCloseTo(
      kotlinNumber("CORNER_MODEL_THRESHOLD"),
      6,
    );
    expect(CORNER_POLICY_THRESHOLDS.agreementIoU).toBeCloseTo(
      kotlinNumber("CORNER_AGREEMENT_IOU"),
      6,
    );
    expect(CORNER_POLICY_HULL_AGREEMENT).toBe("hull-agreement");
  });

  it("rescue gates mirror CORNER_RESCUE_THRESHOLD (0.80) and CORNER_RESCUE_OUTSET_PCT (1.0)", () => {
    expect(kotlinNumber("CORNER_RESCUE_THRESHOLD")).toBeCloseTo(0.8, 6);
    expect(kotlinNumber("CORNER_RESCUE_OUTSET_PCT")).toBeCloseTo(1.0, 6);
    expect(CORNER_RESCUE_THRESHOLDS.modelConfidence).toBeCloseTo(
      kotlinNumber("CORNER_RESCUE_THRESHOLD"),
      6,
    );
    expect(CORNER_RESCUE_THRESHOLDS.outsetPct).toBeCloseTo(
      kotlinNumber("CORNER_RESCUE_OUTSET_PCT"),
      6,
    );
    expect(CORNER_POLICY_RESCUE).toBe("model-rescue");
  });

  it("provenance wire strings match the Kotlin source constants", () => {
    expect(kotlinString("CORNER_SOURCE_HULL")).toBe("classic+model-hull");
    expect(kotlinString("CORNER_SOURCE_RESCUE")).toBe("model-rescue");
    expect(kotlinString("ORIENTATION_SCOPE_FULL_FRAME")).toBe("full-frame");
  });

  it("T30-B dewarp provenance mirrors the grid catalog entry", () => {
    expect(DEWARP_MODEL_VERSION).toBe("8d5f0e6");
    // The grid weights carry the sampling grid next to the image:
    // the auto flatten requires this revision (legacy installs keep
    // the manual flatten and skip the automatic one).
    expect(kotlinStringIn(UVDOC_DEWARPER_SOURCE, "GRID_MODEL_VERSION")).toBe(
      DEWARP_MODEL_VERSION,
    );
    expect(kotlinStringIn(UVDOC_DEWARPER_SOURCE, "GRID_OUTPUT_NAME")).toBe(
      "p2o.pd_op.add.41.0",
    );
    const catalog = readKotlin("ml/ModelCatalog.kt");
    expect(catalog).toContain('version = "8d5f0e6"');
    expect(catalog).toContain("uvdoc-grid-entropia.onnx");
    expect(catalog).toContain(
      "e09d22debbb763de681e14cbcd1aa96897cbaefa0d029df45bfa8e52142c8872",
    );
    // T30-B S5 mirrors of the frozen A7 geometry live beside the
    // provenance so the stored entry stays self-describing.
    expect(A7_DEWARP_TAU).toBeCloseTo(
      kotlinNumberIn(readKotlin("ml/PageDewarpA7.kt"), "TAU"),
      6,
    );
    expect(A7_DEWARP_MARGIN).toBeCloseTo(
      kotlinNumberIn(readKotlin("ml/PageDewarpA7.kt"), "MARGIN_FRAC"),
      6,
    );
    expect(UVDOC_GATE_THRESHOLDS.angleFan).toBeCloseTo(
      kotlinNumberIn(UVDOC_GATE_SOURCE, "T_ANG"),
      6,
    );
    expect(UVDOC_GATE_THRESHOLDS.mirrorTilt).toBeCloseTo(
      kotlinNumberIn(UVDOC_GATE_SOURCE, "T_TILT"),
      6,
    );
    expect(UVDOC_MAX_SIDE).toBe(
      kotlinNumberIn(UVDOC_DEWARPER_SOURCE, "MAX_SIDE"),
    );
    expect(kotlinString("CANDIDATE_SOURCE_HULL")).toBe("agreement-hull");
    expect(kotlinString("CANDIDATE_SOURCE_CLASSIC")).toBe("classic");
    expect(kotlinString("CANDIDATE_SOURCE_MODEL")).toBe("model");
  });

  it("T25 corner provenance mirrors the v4 catalog version", () => {
    expect(CORNER_MODEL_VERSION).toBe("cb76c2f");
    // T25: the preset-table selector keys on the v4 revision; the v3
    // revision keeps its own table for existing installs.
    expect(kotlinString("CORNER_MODEL_V4_VERSION")).toBe(CORNER_MODEL_VERSION);
    expect(kotlinString("CORNER_MODEL_V3_VERSION")).toBe("3af429a");
    expect(kotlinString("CROP_TABLE_LEGACY_ID")).toBe("legacy-v1");
    expect(kotlinString("CROP_TABLE_V3_ID")).toBe("v3-v1");
    expect(kotlinString("CROP_TABLE_V4_ID")).toBe("v4-v1");
    // T27: the v4 revision serves the user-decided table (new id);
    // the shipped T24 calibration keeps its id for the measurement.
    expect(kotlinString("CROP_TABLE_V4_USER_ID")).toBe("v4-user-v1");
    const catalog = readKotlin("ml/ModelCatalog.kt");
    const versions = Array.from(
      catalog.matchAll(/id = "docquadnet-256",\s*\n\s*version = "([^"]+)"/g),
      (m) => m[1],
    );
    expect(versions).toContain(CORNER_MODEL_VERSION);
    expect(versions).toContain("3af429a");
    expect(versions).toContain("a72a7cf");
    // The shipped entry (`all`) is v4; the older two are superseded.
    const shipped = catalog.slice(catalog.indexOf("val all"));
    expect(shipped).toMatch(/id = "docquadnet-256",\s*\n\s*version = "cb76c2f"/);
    expect(catalog).toContain("docquadnet256-entropia-v4.onnx");
    expect(catalog).toContain("docquadnet256-entropia-v3.onnx");
    expect(catalog).toContain("700b533eb6069342c4ab661ac308c5cd38fefcf483443883d8375d3905ef9021");
    expect(catalog).toContain("ec003f57e1e39866041e08e97dbacc9e8104a43f897e135022b01829ab6bf4c7");
  });

  it("documents gates the native side owns but TS does not mirror", () => {
    // If any of these Kotlin constants ever gains a TS twin, mirror it
    // above and drop it from this list. TS intentionally holds NO copy
    // of the preset table: the native side reports the applied preset
    // and TS only records it (see CropPolicyParams).
    const skipped: Array<[string, number]> = [
      ["ORIENTATION_FULL_FRAME_AGREEMENT_THRESHOLD", 0.85],
      ["CORNER_AGREEMENT_IOU_HI", 0.9],
      ["CORNER_HULL_OUTSET_PCT", 2.4],
      ["CORNER_HULL_OUTSET_L4_PCT", 1.5],
      ["CORNER_HULL_OUTSET_L5_PCT", 0.5],
      ["QUAD_MIN_CONFIDENCE", 0.6],
    ];
    for (const [name, expected] of skipped) {
      expect(kotlinNumber(name)).toBeCloseTo(expected, 6);
    }
  });
});

describe("T22 straighten provenance mirrors the AutoCorrect.kt stage constants", () => {
  it("deskew stage wire strings match STRAIGHTEN_METHOD_*", () => {
    expect(kotlinString("STRAIGHTEN_METHOD_NONE")).toBe("none");
    expect(kotlinString("STRAIGHTEN_METHOD_PROJECTION")).toBe("projection");
    expect(kotlinString("STRAIGHTEN_METHOD_PROJECTION_FINE")).toBe(
      "projection-fine",
    );
    expect(kotlinString("STRAIGHTEN_METHOD_PROJECTION_WIDE")).toBe(
      "projection-wide",
    );
    expect(STRAIGHTEN_METHOD_NONE).toBe(
      kotlinString("STRAIGHTEN_METHOD_NONE"),
    );
    expect(STRAIGHTEN_METHOD_PROJECTION).toBe(
      kotlinString("STRAIGHTEN_METHOD_PROJECTION"),
    );
    expect(STRAIGHTEN_METHOD_PROJECTION_FINE).toBe(
      kotlinString("STRAIGHTEN_METHOD_PROJECTION_FINE"),
    );
    expect(STRAIGHTEN_METHOD_PROJECTION_WIDE).toBe(
      kotlinString("STRAIGHTEN_METHOD_PROJECTION_WIDE"),
    );
  });
});
