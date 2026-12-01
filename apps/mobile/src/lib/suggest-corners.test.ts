import { beforeEach, describe, expect, it, vi } from "vitest";

const invokeMock = vi.fn();

vi.mock("@tauri-apps/api/core", () => ({
  invoke: (...args: unknown[]) => invokeMock(...args),
  convertFileSrc: (path: string) => `asset://${path}`,
}));

import { editPhoto, suggestCorners } from "./capture";
import { pointsFromEditQuad } from "./quad-editor";

beforeEach(() => {
  invokeMock.mockReset();
});

describe("suggest_corners (T10 S6c)", () => {
  it("calls the native command with the page path", async () => {
    invokeMock.mockResolvedValueOnce({ quad: null, confidence: 0 });
    const result = await suggestCorners("/data/p.jpg");
    expect(invokeMock).toHaveBeenCalledWith("plugin:capture|suggest_corners", {
      path: "/data/p.jpg",
    });
    expect(result).toEqual({ quad: null, confidence: 0 });
  });

  it("returns the preloaded handles plus confidence", async () => {
    const wire = {
      quad: {
        topLeft: { x: 0.2, y: 0.15 },
        topRight: { x: 0.82, y: 0.22 },
        bottomRight: { x: 0.75, y: 0.88 },
        bottomLeft: { x: 0.12, y: 0.8 },
      },
      confidence: 0.87,
    };
    invokeMock.mockResolvedValueOnce(wire);
    const result = await suggestCorners("/data/p.jpg");
    expect(result.quad).not.toBeNull();
    expect(pointsFromEditQuad(result.quad!)).toHaveLength(4);
    expect(result.confidence).toBe(0.87);
  });
});

describe("edit_photo quad wire (T10 S6c)", () => {
  it("sends the perspective quad without a crop (quad wins)", async () => {
    invokeMock.mockResolvedValueOnce({
      path: "/e.jpg",
      width: 10,
      height: 10,
      bytes: 10,
      location: "none",
    });
    const quad = {
      topLeft: { x: 0.03, y: 0.03 },
      topRight: { x: 0.97, y: 0.03 },
      bottomRight: { x: 0.97, y: 0.97 },
      bottomLeft: { x: 0.03, y: 0.97 },
    };
    await editPhoto("src.jpg", { quad, rotationDegrees: 90 }, false);
    expect(invokeMock).toHaveBeenCalledWith("plugin:capture|edit_photo", {
      srcPath: "src.jpg",
      rotationDegrees: 90,
      straightenDegrees: null,
      crop: null,
      quad,
      quality: null,
      filter: null,
      gpsEnabled: false,
    });
  });

  it("rectangle mode still sends exactly the legacy edit (no quad)", async () => {
    // Pins the pre-T10 rectangle path: same args as the old PageEditor.
    invokeMock.mockResolvedValueOnce({
      path: "/e.jpg",
      width: 10,
      height: 10,
      bytes: 10,
      location: "none",
    });
    await editPhoto(
      "src.jpg",
      {
        rotationDegrees: 90,
        straightenDegrees: 5,
        crop: { x: 0.1, y: 0.2, width: 0.5, height: 0.4 },
      },
      false,
    );
    expect(invokeMock).toHaveBeenCalledWith("plugin:capture|edit_photo", {
      srcPath: "src.jpg",
      rotationDegrees: 90,
      straightenDegrees: 5,
      crop: { x: 0.1, y: 0.2, width: 0.5, height: 0.4 },
      quad: null,
      quality: null,
      filter: null,
      gpsEnabled: false,
    });
  });
});

describe("edit_photo aspectGuard wire (T26 S5/S6)", () => {
  it("sends the guard flag only when set (model-path autosave)", async () => {
    invokeMock.mockResolvedValueOnce({
      path: "/e.jpg",
      width: 10,
      height: 10,
      bytes: 10,
      location: "none",
    });
    await editPhoto("src.jpg", { rotationDegrees: 0, aspectGuard: true }, false);
    expect(invokeMock).toHaveBeenCalledWith("plugin:capture|edit_photo", {
      srcPath: "src.jpg",
      rotationDegrees: 0,
      straightenDegrees: null,
      crop: null,
      quad: null,
      quality: null,
      filter: null,
      gpsEnabled: false,
      aspectGuard: true,
    });
  });
});
