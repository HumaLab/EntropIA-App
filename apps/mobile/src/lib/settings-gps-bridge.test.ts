import { afterEach, describe, expect, it, vi } from "vitest";

const invokeMock = vi.fn();

vi.mock("@tauri-apps/api/core", () => ({
  invoke: (...args: unknown[]) => invokeMock(...args),
  convertFileSrc: (path: string) => `asset://${path}`,
}));

import { disableNativeGps, ensurePreciseLocation, isTauriBridgePresent } from "./settings";
import { resolveGpsToggleAfterPermission } from "./gps";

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

describe("native GPS switch gating (R1-GPS-BACKEND-BYPASS)", () => {
  it("turning off calls the native disable path (enable: false, no dialog)", async () => {
    vi.stubGlobal("__TAURI_INTERNALS__", {});
    invokeMock.mockResolvedValueOnce({ granted: true, precise: false });
    await disableNativeGps();
    expect(invokeMock).toHaveBeenCalledWith("plugin:capture|request_location_permission", { enable: false });
  });

  it("enabling takes the native confirm path and needs precise: true", async () => {
    vi.stubGlobal("__TAURI_INTERNALS__", {});
    invokeMock.mockResolvedValueOnce({ granted: true, precise: false });
    const denied = await ensurePreciseLocation();
    expect(invokeMock).toHaveBeenCalledWith(
      "plugin:capture|request_location_permission",
      {},
    );
    expect(resolveGpsToggleAfterPermission(true, denied.precise)).toEqual({
      enabled: false,
      errorKey: "gpsPermissionDenied",
    });
  });

  it("forwards the app language on the real Ajustes enable path (F1 GPS)", async () => {
    // F1: SettingsScreen calls `ensurePreciseLocation(getLang())` so the
    // native rationale renders in the app language, not the device locale.
    vi.stubGlobal("__TAURI_INTERNALS__", {});
    invokeMock.mockResolvedValueOnce({ granted: true, precise: true });
    await ensurePreciseLocation("es");
    expect(invokeMock).toHaveBeenCalledWith("plugin:capture|request_location_permission", {
      lang: "es",
    });
    invokeMock.mockResolvedValueOnce({ granted: true, precise: true });
    await ensurePreciseLocation("en");
    expect(invokeMock).toHaveBeenCalledWith("plugin:capture|request_location_permission", {
      lang: "en",
    });
  });
});
