import { describe, expect, it } from "vitest";
import {
  buildCapturePhotoArgs,
  buildDocumentSessionArgs,
  buildEditPhotoArgs,
  formatCoordinates,
  parseCaptureLocation,
  parseLocationPermission,
  photoCoords,
  resolveGpsToggleAfterPermission,
  sessionCoords,
  sessionTakenAtList,
} from "./gps";

describe("gps capture args", () => {
  it("passes gpsEnabled through on every capture/edit", () => {
    expect(buildCapturePhotoArgs(true)).toEqual({ gpsEnabled: true });
    expect(buildCapturePhotoArgs(false)).toEqual({ gpsEnabled: false });
    expect(buildDocumentSessionArgs(true)).toEqual({ gpsEnabled: true });
    expect(buildEditPhotoArgs("a.jpg", {}, true).gpsEnabled).toBe(true);
    expect(buildEditPhotoArgs("a.jpg", {}, false).gpsEnabled).toBe(false);
  });

  it("parses the native location status, defaulting to none", () => {
    expect(parseCaptureLocation({ location: "written" })).toBe("written");
    expect(parseCaptureLocation({ location: "none" })).toBe("none");
    expect(parseCaptureLocation({})).toBe("none");
    expect(parseCaptureLocation(null)).toBe("none");
    expect(parseCaptureLocation({ location: "bogus" })).toBe("none");
  });

  it("parses document session locations per capture", () => {
    expect(parseCaptureLocation({ locations: ["written", "none"] }, 0)).toBe("written");
    expect(parseCaptureLocation({ locations: ["written", "none"] }, 1)).toBe("none");
    expect(parseCaptureLocation({ locations: [] }, 0)).toBe("none");
  });
});

describe("coordinates (R6 S6)", () => {
  it("formats a fix as lat, lon with 5 decimals", () => {
    expect(formatCoordinates(-34.90569, -56.16447)).toBe("-34.90569, -56.16447");
    expect(formatCoordinates(0, 0)).toBe("0.00000, 0.00000");
  });

  it("rejects non-finite coordinates", () => {
    expect(formatCoordinates(Number.NaN, -56.16447)).toBeNull();
    expect(formatCoordinates(-34.9, Number.POSITIVE_INFINITY)).toBeNull();
    expect(formatCoordinates("x", -56.16447)).toBeNull();
    expect(formatCoordinates(undefined, undefined)).toBeNull();
  });

  it("takes the first usable fix of a document session", () => {
    expect(
      sessionCoords({ latitudes: [null, -34.90569], longitudes: [null, -56.16447] }, true),
    ).toEqual({ latitude: -34.90569, longitude: -56.16447 });
    expect(sessionCoords({ latitudes: [], longitudes: [] }, true)).toBeNull();
    expect(sessionCoords({}, true)).toBeNull();
  });

  it("never returns coordinates with GPS off", () => {
    expect(
      sessionCoords({ latitudes: [-34.90569], longitudes: [-56.16447] }, false),
    ).toBeNull();
    expect(photoCoords({ latitude: -34.90569, longitude: -56.16447 }, false)).toBeNull();
  });

  it("lists per-shot capture times, nulling garbage", () => {
    expect(sessionTakenAtList({ takenAt: [1000, 2000] })).toEqual([1000, 2000]);
    expect(sessionTakenAtList({ takenAt: [1000, null, "x", Number.NaN] })).toEqual([
      1000,
      null,
      null,
      null,
    ]);
  });

  it("reads an empty takenAt list without the extra (older natives)", () => {
    expect(sessionTakenAtList({})).toEqual([]);
  });

  it("reads the single photo fix, ignoring garbage", () => {
    expect(photoCoords({ latitude: -34.90569, longitude: -56.16447 }, true)).toEqual({
      latitude: -34.90569,
      longitude: -56.16447,
    });
    expect(photoCoords({ latitude: -34.90569 }, true)).toBeNull();
    expect(photoCoords({}, true)).toBeNull();
  });
});

describe("gps permission flow", () => {
  it("turning on needs precise permission; turning off does not", () => {
    expect(resolveGpsToggleAfterPermission(true, true)).toEqual({ enabled: true });
    expect(resolveGpsToggleAfterPermission(true, false)).toEqual({
      enabled: false,
      errorKey: "gpsPermissionDenied",
    });
  });

  it("parses the native permission result, requiring precise", () => {
    expect(parseLocationPermission({ granted: true, precise: true })).toEqual({
      granted: true,
      precise: true,
    });
    expect(parseLocationPermission({ granted: true, precise: false }).precise).toBe(false);
    expect(parseLocationPermission(null)).toEqual({ granted: false, precise: false });
  });
});
