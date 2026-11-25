import { beforeEach, describe, expect, it, vi } from "vitest";

const invokeMock = vi.fn();

vi.mock("@tauri-apps/api/core", () => ({
  invoke: (...args: unknown[]) => invokeMock(...args),
  convertFileSrc: (path: string) => `asset://${path}`,
}));

import {
  captureDocumentSession,
  capturePhoto,
  capturePhotos,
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
      lang: null,
    });

    invokeMock.mockResolvedValueOnce({ paths: [], locations: [] });
    await captureDocumentSession(false);
    expect(invokeMock).toHaveBeenCalledWith(
      "plugin:capture|capture_document_session",
      { gpsEnabled: false, lang: null },
    );
  });

  it("defaults gpsEnabled to false to preserve the GPS-off behavior", async () => {
    invokeMock.mockResolvedValueOnce({ path: "/a.jpg", location: "none" });
    await capturePhoto();
    expect(invokeMock).toHaveBeenCalledWith("plugin:capture|capture_photo", {
      gpsEnabled: false,
      lang: null,
    });

    invokeMock.mockResolvedValueOnce({ path: "/a.jpg", location: "none" });
    await capturePhoto(true, "en");
    expect(invokeMock).toHaveBeenCalledWith("plugin:capture|capture_photo", {
      gpsEnabled: true,
      lang: "en",
    });
  });

  it("bursts photos through the new command with GPS and language", async () => {
    // R11 S11: the batch/cover «Foto» flow stays open (burst) and the
    // app language travels for the camera button labels.
    invokeMock.mockResolvedValueOnce({ paths: ["/a.jpg"], locations: ["none"] });
    await capturePhotos(true, "es");
    expect(invokeMock).toHaveBeenCalledWith("plugin:capture|capture_photos", {
      gpsEnabled: true,
      lang: "es",
    });

    invokeMock.mockResolvedValueOnce({ paths: [], locations: [] });
    await capturePhotos();
    expect(invokeMock).toHaveBeenCalledWith("plugin:capture|capture_photos", {
      gpsEnabled: false,
      lang: null,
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
      filter: null,
      gpsEnabled: false,
    });
  });

  it("pins filter=original to the pre-filter pipeline (null on the wire)", async () => {
    // T8 S6a: omitting the filter must keep sending null so the native
    // default (`original`) skips every pixel operation.
    invokeMock.mockResolvedValueOnce({
      path: "/e.jpg",
      width: 10,
      height: 10,
      bytes: 10,
      location: "none",
    });
    await editPhoto("src.jpg", { rotationDegrees: 90, filter: "original" });
    expect(invokeMock).toHaveBeenCalledWith("plugin:capture|edit_photo", {
      srcPath: "src.jpg",
      rotationDegrees: 90,
      straightenDegrees: null,
      crop: null,
      quad: null,
      quality: null,
      filter: "original",
      gpsEnabled: false,
    });
  });

  it("passes the document filter through to the native edit", async () => {
    invokeMock.mockResolvedValueOnce({
      path: "/e.jpg",
      width: 10,
      height: 10,
      bytes: 10,
      location: "none",
    });
    await editPhoto("src.jpg", { filter: "bw" }, false);
    expect(invokeMock).toHaveBeenCalledWith("plugin:capture|edit_photo", {
      srcPath: "src.jpg",
      rotationDegrees: null,
      straightenDegrees: null,
      crop: null,
      quad: null,
      quality: null,
      filter: "bw",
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
