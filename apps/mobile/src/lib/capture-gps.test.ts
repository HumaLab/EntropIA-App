import { beforeEach, describe, expect, it, vi } from "vitest";

const invokeMock = vi.fn();

vi.mock("@tauri-apps/api/core", () => ({
  invoke: (...args: unknown[]) => invokeMock(...args),
  convertFileSrc: (path: string) => `asset://${path}`,
}));

import {
  captureDocumentSession,
  capturePhoto,
  editPhoto,
  requestLocationPermission,
} from "./capture";

beforeEach(() => {
  invokeMock.mockReset();
});

describe("capture GPS argument building (T4 S2)", () => {
  it("passes gpsEnabled on photo and session captures", async () => {
    invokeMock.mockResolvedValueOnce({ path: "/a.jpg", location: "written" });
    await capturePhoto(true);
    expect(invokeMock).toHaveBeenCalledWith("plugin:capture|capture_photo", {
      gpsEnabled: true,
    });

    invokeMock.mockResolvedValueOnce({ paths: [], locations: [] });
    await captureDocumentSession(false);
    expect(invokeMock).toHaveBeenCalledWith(
      "plugin:capture|capture_document_session",
      { gpsEnabled: false },
    );
  });

  it("defaults gpsEnabled to false to preserve the GPS-off behavior", async () => {
    invokeMock.mockResolvedValueOnce({ path: "/a.jpg", location: "none" });
    await capturePhoto();
    expect(invokeMock).toHaveBeenCalledWith("plugin:capture|capture_photo", {
      gpsEnabled: false,
    });
  });

  it("passes gpsEnabled on edits so GPS-off strips location", async () => {
    invokeMock.mockResolvedValueOnce({
      path: "/e.jpg",
      width: 10,
      height: 10,
      bytes: 10,
      location: "none",
    });
    await editPhoto("src.jpg", { rotationDegrees: 90 }, false);
    expect(invokeMock).toHaveBeenCalledWith("plugin:capture|edit_photo", {
      srcPath: "src.jpg",
      rotationDegrees: 90,
      straightenDegrees: null,
      crop: null,
      quad: null,
      quality: null,
      gpsEnabled: false,
    });
  });

  it("requests precise location permission for the Settings switch", async () => {
    invokeMock.mockResolvedValueOnce({ granted: true, precise: true });
    const result = await requestLocationPermission();
    expect(invokeMock).toHaveBeenCalledWith(
      "plugin:capture|request_location_permission",
      {},
    );
    expect(result).toEqual({ granted: true, precise: true });
  });
});
