import { describe, expect, it } from "vitest";
import {
  editParamsToOptions,
  emptyEditParams,
  hasEdits,
  parseEditParams,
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
