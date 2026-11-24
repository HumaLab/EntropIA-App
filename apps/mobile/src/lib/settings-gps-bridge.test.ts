import { afterEach, describe, expect, it, vi } from "vitest";

const invokeMock = vi.fn();

vi.mock("@tauri-apps/api/core", () => ({
  invoke: (...args: unknown[]) => invokeMock(...args),
  convertFileSrc: (path: string) => `asset://${path}`,
}));

import { ensurePreciseLocation, isTauriBridgePresent } from "./settings";

afterEach(() => {
  invokeMock.mockReset();
  vi.unstubAllGlobals();
});

describe("ensurePreciseLocation bridge gating (MEDIUM finding 2)", () => {
  it("propagates a real rejection when the Tauri bridge is present", async () => {
    vi.stubGlobal("__TAURI_INTERNALS__", {});
    invokeMock.mockRejectedValueOnce(new Error("denied"));
    await expect(ensurePreciseLocation()).rejects.toThrow("denied");
    expect(isTauriBridgePresent()).toBe(true);
  });

  it("falls back to granted only when the bridge is absent (desktop/dev)", async () => {
    // No Tauri markers on the global scope and no window bridge object.
    vi.stubGlobal("__TAURI_INTERNALS__", undefined);
    vi.stubGlobal("__TAURI__", undefined);
    invokeMock.mockRejectedValueOnce(new Error("no bridge"));
    await expect(ensurePreciseLocation()).resolves.toEqual({
      granted: true,
      precise: true,
    });
    expect(isTauriBridgePresent()).toBe(false);
  });
});
