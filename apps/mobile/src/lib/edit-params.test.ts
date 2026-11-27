import { describe, expect, it } from "vitest";
import {
  editParamsToOptions,
  emptyEditParams,
  hasEdits,
  parseEditParams,
  resolveInitialEdit,
  serializeEditParams,
  type EditParams,
} from "./edit-params";

describe("emptyEditParams", () => {
  it("starts clean: no rotation, no crop, no quad, original filter", () => {
    const params = emptyEditParams();
    expect(params.quarterTurns).toBe(0);
    expect(params.straighten).toBe(0);
    expect(params.useCrop).toBe(false);
    expect(params.mode).toBe("rectangle");
    expect(params.filter).toBe("original");
    expect(hasEdits(params)).toBe(false);
  });
});

describe("parseEditParams", () => {
  it("round-trips through JSON", () => {
    const params: EditParams = {
      ...emptyEditParams(),
      quarterTurns: 1,
      straighten: 2.5,
      useCrop: true,
      crop: { x: 0.1, y: 0.1, width: 0.5, height: 0.5 },
      mode: "perspective",
      quad: [
        { x: 0.1, y: 0.1 },
        { x: 0.9, y: 0.1 },
        { x: 0.9, y: 0.9 },
        { x: 0.1, y: 0.9 },
      ],
      filter: "bw",
    };
    const back = parseEditParams(serializeEditParams(params));
    expect(back).toEqual(params);
  });

  it("falls back to defaults on null, garbage or unknown filters", () => {
    expect(parseEditParams(null)).toEqual(emptyEditParams());
    expect(parseEditParams("no-json")).toEqual(emptyEditParams());
    expect(parseEditParams({ filter: "sepia", quarterTurns: 9 })).toEqual({
      ...emptyEditParams(),
      quarterTurns: 1,
    });
  });

  it("clamps the straighten angle and rejects invalid quads", () => {
    const params = parseEditParams({
      straighten: 99,
      mode: "perspective",
      quad: [
        { x: 0, y: 0 },
        { x: 0, y: 0 },
        { x: 0, y: 0 },
        { x: 0, y: 0 },
      ],
    });
    expect(params.straighten).toBe(15);
    // A degenerate quad never persists: the editor reopens on the inset.
    expect(params.quad).toEqual(emptyEditParams().quad);
  });

  it("round-trips the auto mark for automatic corrections", () => {
    const auto = parseEditParams(
      serializeEditParams({ ...emptyEditParams(), useCrop: true, auto: true }),
    );
    expect(auto.auto).toBe(true);
    expect(auto.useCrop).toBe(true);
    // Old rows and manual saves without the key read as not-auto.
    expect(parseEditParams("{}").auto).toBe(false);
    expect(parseEditParams({ useCrop: true }).auto).toBe(false);
  });
});

describe("resolveInitialEdit", () => {
  // R7c R3-003: pages/photos edited before R7a have an edited file but no
  // edit_state. The editor must prefill what is known, warn with a banner,
  // and never silently replace the file on open.
  it("treats an edited file without params as a legacy edit", () => {
    const resolved = resolveInitialEdit({
      initialParamsJson: null,
      hasEditedFile: true,
      storedFilter: "bw",
    });
    expect(resolved.legacy).toBe(true);
    // What is known is prefilled (the stored filter for documents).
    expect(resolved.params.filter).toBe("bw");
    // Everything else stays at the identity edit.
    expect(resolved.params).toEqual({
      ...emptyEditParams(),
      filter: "bw",
    });
  });

  it("falls back to the original filter when nothing stored is known", () => {
    const resolved = resolveInitialEdit({
      initialParamsJson: null,
      hasEditedFile: true,
    });
    expect(resolved.legacy).toBe(true);
    expect(resolved.params).toEqual(emptyEditParams());
  });

  it("is not legacy when params exist or no edited file exists", () => {
    const params = serializeEditParams({
      ...emptyEditParams(),
      quarterTurns: 1,
    });    const stored = resolveInitialEdit({
      initialParamsJson: params,
      hasEditedFile: true,
      storedFilter: "bw",
    });
    // Stored params win over the file: no banner, no prefill.
    expect(stored.legacy).toBe(false);
    expect(stored.params.quarterTurns).toBe(1);
    expect(stored.params.filter).toBe("original");

    const fresh = resolveInitialEdit({
      initialParamsJson: null,
      hasEditedFile: false,
    });
    expect(fresh.legacy).toBe(false);
    expect(fresh.params).toEqual(emptyEditParams());
  });

  it("R9b: the editor takes ownership, so the auto mark is cleared on open", () => {
    const autoJson = serializeEditParams({
      ...emptyEditParams(),
      useCrop: true,
      auto: true,
    });
    const resolved = resolveInitialEdit({
      initialParamsJson: autoJson,
      hasEditedFile: true,
    });
    expect(resolved.legacy).toBe(false);
    expect(resolved.params.useCrop).toBe(true);
    // Later saves from here are the user's, never auto corrections.
    expect(resolved.params.auto).toBe(false);
  });
});

describe("editParamsToOptions", () => {
  it("maps the empty params to the legacy rectangle edit (no crop)", () => {
    expect(editParamsToOptions(emptyEditParams(), true)).toEqual({
      rotationDegrees: 0,
      straightenDegrees: 0,
      quality: 90,
      filter: "original",
    });
  });

  it("sends rotation, crop and filter in rectangle mode", () => {
    const options = editParamsToOptions(
      {
        ...emptyEditParams(),
        quarterTurns: 3,
        useCrop: true,
        crop: { x: 0.1, y: 0.2, width: 0.5, height: 0.4 },
        filter: "enhanced",
      },
      true,
    );
    expect(options.rotationDegrees).toBe(270);
    expect(options.crop).toEqual({ x: 0.1, y: 0.2, width: 0.5, height: 0.4 });
    expect(options.filter).toBe("enhanced");
    expect(options.quad).toBeUndefined();
  });

  it("sends the quad and never the crop in perspective mode", () => {
    const quad = emptyEditParams().quad;
    const options = editParamsToOptions(
      { ...emptyEditParams(), mode: "perspective", quad },
      false,
    );
    expect(options.quad).toBeDefined();
    expect(options.crop).toBeUndefined();
    expect(options.filter).toBeUndefined();
  });

  it("detects edits for rotation, straighten, crop, quad and filter", () => {
    expect(hasEdits({ ...emptyEditParams(), quarterTurns: 1 })).toBe(true);
    expect(hasEdits({ ...emptyEditParams(), straighten: 0.5 })).toBe(true);
    expect(hasEdits({ ...emptyEditParams(), useCrop: true })).toBe(true);
    expect(hasEdits({ ...emptyEditParams(), mode: "perspective" })).toBe(true);
    expect(hasEdits({ ...emptyEditParams(), filter: "bw" })).toBe(true);
  });
});

describe("processing provenance (T6 S6)", () => {
  const provenance = {
    orientation: { source: "neural", model: "pp-lcnet-doc-ori", version: "7330ab7", sha256: "af9a", probability: 0.91 },
  };

  it("survives a parse and serialize round trip, so a later manual edit keeps it", () => {
    const raw = JSON.stringify({ ...JSON.parse(serializeEditParams(emptyEditParams())), auto: true, processing: provenance });
    const parsed = parseEditParams(raw);
    expect(parsed.processing).toEqual(provenance);
    const edited = { ...parsed, quarterTurns: 1 as const, auto: false };
    expect(JSON.parse(serializeEditParams(edited)).processing).toEqual(provenance);
  });

  it("is omitted when absent, leaving the serialized params unchanged", () => {
    const json = serializeEditParams(emptyEditParams());
    expect(JSON.parse(json)).not.toHaveProperty("processing");
    expect(parseEditParams(json).processing).toBeUndefined();
  });

  it("ignores a non-object processing value", () => {
    const raw = JSON.stringify({ processing: "neural" });
    expect(parseEditParams(raw).processing).toBeUndefined();
    expect(parseEditParams(JSON.stringify({ processing: [1] })).processing).toBeUndefined();
  });
});

describe("dewarp edit step (T12 S6)", () => {
  it("round-trips the dewarp marker and flags it as an edit", async () => {
    const { emptyEditParams, hasEdits, parseEditParams, serializeEditParams } = await import("./edit-params");
    const params = {
      ...emptyEditParams(),
      dewarp: { model: "uvdoc", version: "3bcf535", sha256: "abc123" },
    };
    expect(hasEdits(params)).toBe(true);
    const back = parseEditParams(serializeEditParams(params));
    expect(back).toEqual(params);
  });

  it("drops a malformed dewarp marker back to the identity edit", async () => {
    const { emptyEditParams, hasEdits, parseEditParams } = await import("./edit-params");
    const back = parseEditParams(JSON.stringify({ dewarp: { model: "uvdoc" } }));
    expect(back.dewarp).toBeUndefined();
    expect(hasEdits(back)).toBe(false);
  });

  it("passes the dewarp flag to edit_photo after perspective/rotation", async () => {
    const { editParamsToOptions, emptyEditParams } = await import("./edit-params");
    const options = editParamsToOptions(
      { ...emptyEditParams(), dewarp: { model: "uvdoc", version: "3bcf535", sha256: "abc123" } },
      false,
    );
    expect(options.dewarp).toBe(true);
    expect(editParamsToOptions(emptyEditParams(), false).dewarp ?? null).toBeNull();
  });
});
