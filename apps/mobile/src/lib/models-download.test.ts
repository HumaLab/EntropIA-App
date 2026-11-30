/**
 * R2-007/R2-008/R3-002/R3-003 Settings+Models download-state helpers.
 *
 * The backend owns download state: `list_models` reports a `partial`
 * entry with `bytesDone`/`totalBytes` while a job runs, so every screen
 * derives progress/Cancel from the entries instead of tracking jobs
 * locally. A Settings-started download therefore shows up in the Models
 * screen (progress + Cancel) with no fire-and-forget bookkeeping.
 */

import { describe, expect, it } from "vitest";

import {
  deletionSucceeded,
  isCornerInstalled,
  isDownloadActive,
  isOrientationInstalled,
  isUpdateOffer,
  showUpdateBanner,
} from "./models-download";
import { CORNER_MODEL_ID, ORIENTATION_MODEL_ID, type ModelInfo } from "./models";

function model(overrides: Partial<ModelInfo> = {}): ModelInfo {
  return {
    id: ORIENTATION_MODEL_ID,
    version: "7330ab7",
    task: "doc-orientation",
    displayName: "Orientación de páginas",
    tier: "intelligent",
    format: "onnx",
    license: "Apache-2.0",
    licenseUrl: "https://example.invalid/license",
    sourceUrl: "https://example.invalid/model",
    files: [{ name: "inference.onnx", bytes: 6788069, sha256: "x" }],
    status: "notInstalled",
    bytesDone: 0,
    totalBytes: 6788069,
    ...overrides,
  };
}

describe("isOrientationInstalled (R2-007 single source)", () => {
  it("is true only for a usable (installed) orientation entry", () => {
    expect(isOrientationInstalled([model({ status: "installed" })])).toBe(true);
    expect(isOrientationInstalled([model({ status: "partial" })])).toBe(false);
    expect(isOrientationInstalled([model({ status: "corrupt" })])).toBe(false);
    expect(isOrientationInstalled([model({ status: "notInstalled" })])).toBe(false);
  });

  it("ignores other models and an empty catalog", () => {
    expect(isOrientationInstalled([])).toBe(false);
    expect(
      isOrientationInstalled([model({ id: "other-model", status: "installed" })]),
    ).toBe(false);
    expect(
      isOrientationInstalled([
        model({ id: "other-model", status: "installed" }),
        model({ status: "installed" }),
      ]),
    ).toBe(true);
  });
});

describe("isCornerInstalled (T5/T6 single source)", () => {
  it("is true only for a usable (installed) corner entry", () => {
    const corner = { id: CORNER_MODEL_ID, status: "installed" } as Partial<ModelInfo>;
    expect(isCornerInstalled([model({ ...corner })])).toBe(true);
    expect(isCornerInstalled([model({ ...corner, status: "partial" })])).toBe(false);
    expect(isCornerInstalled([model({ ...corner, status: "corrupt" })])).toBe(false);
    expect(isCornerInstalled([model({ ...corner, status: "notInstalled" })])).toBe(false);
  });

  it("ignores the orientation entry and an empty catalog", () => {
    expect(isCornerInstalled([])).toBe(false);
    expect(isCornerInstalled([model({ status: "installed" })])).toBe(false);
    expect(
      isCornerInstalled([
        model({ status: "installed" }),
        model({ id: CORNER_MODEL_ID, status: "installed" }),
      ]),
    ).toBe(true);
  });
});

describe("isDownloadActive (R2-008/R3-002 backend-driven state)", () => {
  it("treats a backend partial entry as active even without a local job", () => {
    // A Settings-started job: this screen owns no job id, yet the entry
    // carries progress, so it must show Cancel, not Download.
    const partial = model({ status: "partial", bytesDone: 1024 });
    expect(isDownloadActive(partial, new Set())).toBe(true);
  });

  it("treats a locally started job as active before progress arrives", () => {
    const fresh = model({ status: "notInstalled" });
    expect(isDownloadActive(fresh, new Set([ORIENTATION_MODEL_ID]))).toBe(true);
    expect(isDownloadActive(fresh, new Set())).toBe(false);
  });

  it("is inactive for settled entries without a local job", () => {
    expect(isDownloadActive(model({ status: "installed" }), new Set())).toBe(false);
    expect(isDownloadActive(model({ status: "corrupt" }), new Set())).toBe(false);
  });
});

describe("deletionSucceeded (R3-003 deleted flag)", () => {
  it("reports success only when the backend removed something", () => {
    expect(deletionSucceeded({ deleted: true })).toBe(true);
    expect(deletionSucceeded({ deleted: false })).toBe(false);
  });
});

describe("isUpdateOffer (T18 legacy installed, current missing)", () => {
  it("offers the update only on a usable entry flagged by the backend", () => {
    expect(
      isUpdateOffer(model({ id: CORNER_MODEL_ID, status: "installed", updateAvailable: true })),
    ).toBe(true);
    expect(
      isUpdateOffer(model({ id: CORNER_MODEL_ID, status: "installed" })),
    ).toBe(false);
    expect(
      isUpdateOffer(
        model({ id: CORNER_MODEL_ID, status: "installed", updateAvailable: false }),
      ),
    ).toBe(false);
    // A partial download is progress + Cancel, never the update offer.
    expect(
      isUpdateOffer(model({ id: CORNER_MODEL_ID, status: "partial", updateAvailable: true })),
    ).toBe(false);
    expect(
      isUpdateOffer(model({ id: CORNER_MODEL_ID, status: "notInstalled", updateAvailable: true })),
    ).toBe(false);
  });
});

describe("isDewarpInstalled (T12 B single source)", () => {  it("is true only for a usable (installed) dewarp entry", async () => {
    const { isDewarpInstalled } = await import("./models-download");
    const { DEWARP_MODEL_ID } = await import("./models");
    const dewarp = { id: DEWARP_MODEL_ID, status: "installed" } as Partial<ModelInfo>;
    expect(isDewarpInstalled([model({ ...dewarp })])).toBe(true);
    expect(isDewarpInstalled([model({ ...dewarp, status: "partial" })])).toBe(false);
    expect(isDewarpInstalled([model({ ...dewarp, status: "corrupt" })])).toBe(false);
    expect(isDewarpInstalled([model({ ...dewarp, status: "notInstalled" })])).toBe(false);
  });

  it("ignores other entries and an empty catalog", async () => {
    const { isDewarpInstalled } = await import("./models-download");
    const { DEWARP_MODEL_ID } = await import("./models");
    expect(isDewarpInstalled([])).toBe(false);
    expect(isDewarpInstalled([model({ status: "installed" })])).toBe(false);
    expect(
      isDewarpInstalled([
        model({ status: "installed" }),
        model({ id: DEWARP_MODEL_ID, status: "installed" }),
      ]),
    ).toBe(true);
  });
});

describe("showUpdateBanner (R3-004 steady state only)", () => {
  const updateEntry = () =>
    model({ id: CORNER_MODEL_ID, status: "installed", updateAvailable: true });

  it("shows the banner on an update offer with no download running", () => {
    expect(showUpdateBanner(updateEntry(), new Set())).toBe(true);
  });

  it("hides the banner while a locally started download runs", () => {
    // Steady-state entry, job just started: progress has not flipped
    // the status to partial yet, but the local id already marks it.
    expect(showUpdateBanner(updateEntry(), new Set([CORNER_MODEL_ID]))).toBe(false);
  });

  it("hides the banner while the backend reports a partial download", () => {
    const partial = model({
      id: CORNER_MODEL_ID,
      status: "partial",
      bytesDone: 1024,
      updateAvailable: true,
    });
    expect(showUpdateBanner(partial, new Set())).toBe(false);
  });

  it("hides the banner without an update offer", () => {
    expect(showUpdateBanner(model({ status: "installed" }), new Set())).toBe(false);
    expect(
      showUpdateBanner(
        model({ status: "installed", updateAvailable: false }),
        new Set(),
      ),
    ).toBe(false);
  });
});

describe("R3-001 the update offer never replaces Delete", () => {
  it("shows both Update and Delete on an update-available entry", async () => {
    const { isDeleteVisible } = await import("./models");
    const entry = model({
      id: CORNER_MODEL_ID,
      status: "installed",
      updateAvailable: true,
    });
    // Both button conditions hold together in steady state: the Update
    // branch and the Delete button render at once.
    expect(isUpdateOffer(entry)).toBe(true);
    expect(isDownloadActive(entry, new Set())).toBe(false);
    expect(isDeleteVisible(entry)).toBe(true);
  });
});
