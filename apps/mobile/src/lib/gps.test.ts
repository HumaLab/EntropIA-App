import { describe, expect, it } from "vitest";
import {
  buildCapturePhotoArgs,
  buildDocumentSessionArgs,
  buildEditPhotoArgs,
  parseCaptureLocation,
  parseLocationPermission,
  resolveGpsToggleAfterPermission,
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
