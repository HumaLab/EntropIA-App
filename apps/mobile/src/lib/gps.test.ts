import { describe, expect, it } from "vitest";
import {
  approxMeters,
  buildCapturePhotoArgs,
  buildDocumentSessionArgs,
  buildEditPhotoArgs,
  buildLocationPermissionArgs,
  formatApproxNotice,
  formatCoordinates,
  gpsNoticeForShot,
  normalizeAppLang,
  normalizeBatchName,
  parseCaptureLocation,
  parseLocationPermission,
  photoAccuracy,
  photoCoords,
  resolveGpsToggleAfterPermission,
  sessionAccuraciesList,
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

describe("approximate fixes (S6 coarse fallback)", () => {
  it("parses the approximate location status per shot", () => {
    expect(parseCaptureLocation({ location: "approximate" })).toBe("approximate");
    expect(parseCaptureLocation({ locations: ["written", "approximate", "none"] }, 1)).toBe(
      "approximate",
    );
    // GPS off still means no notice at all.
    expect(gpsNoticeForShot(false, "approximate", 200)).toBe("ok");
  });

  it("lists per-shot accuracies parallel to paths, nulling garbage", () => {
    expect(sessionAccuraciesList({ accuracies: [30, 200, null] }, true)).toEqual([
      30, 200, null,
    ]);
    expect(sessionAccuraciesList({ accuracies: [30, "x", Number.NaN] }, true)).toEqual([
      30, null, null,
    ]);
    expect(sessionAccuraciesList({}, true)).toEqual([]);
    expect(sessionAccuraciesList({ accuracies: [200] }, false)).toEqual([null]);
  });

  it("reads the single photo accuracy, ignoring garbage", () => {
    expect(photoAccuracy({ accuracy: 150 }, true)).toBe(150);
    expect(photoAccuracy({ accuracy: "x" }, true)).toBeNull();
    expect(photoAccuracy({}, true)).toBeNull();
    expect(photoAccuracy({ accuracy: 150 }, false)).toBeNull();
  });

  it("decides the banner kind per shot: ok, approximate, or none", () => {
    expect(gpsNoticeForShot(false, "none", null)).toBe("ok");
    expect(gpsNoticeForShot(true, "written", null)).toBe("ok");
    expect(gpsNoticeForShot(true, "written", 30)).toBe("ok");
    expect(gpsNoticeForShot(true, "written", 200)).toBe("approximate");
    expect(gpsNoticeForShot(true, "approximate", 200)).toBe("approximate");
    expect(gpsNoticeForShot(true, "none", null)).toBe("none");
    expect(gpsNoticeForShot(true, "none", 200)).toBe("none");
    expect(gpsNoticeForShot(true, "bogus", null)).toBe("none");
  });

  it("rounds the approximate notice to whole meters", () => {
    expect(approxMeters("approximate", 200.4)).toBe(200);
    expect(approxMeters("approximate", 30)).toBeNull();
    expect(approxMeters("written", 200)).toBe(200);
    expect(approxMeters("written", null)).toBeNull();
    expect(approxMeters("none", 200)).toBeNull();
    expect(formatApproxNotice("Aproximada (±{m} m).", 200)).toBe("Aproximada (±200 m).");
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

  it("keeps only es/en as the app language for native dialogs", () => {
    // I8 (a): the web layer passes the app language; anything else
    // reads null so the native side follows the device locale.
    expect(normalizeAppLang("es")).toBe("es");
    expect(normalizeAppLang("en")).toBe("en");
    expect(normalizeAppLang(null)).toBeNull();
    expect(normalizeAppLang(undefined)).toBeNull();
    expect(normalizeAppLang("")).toBeNull();
    expect(normalizeAppLang("pt")).toBeNull();
  });

  it("builds the location-permission payload with the app language only when known", () => {
    // I8 (a): absent language keeps the legacy wire exactly (`{}`),
    // so the native side follows the device locale as before.
    expect(buildLocationPermissionArgs()).toEqual({});
    expect(buildLocationPermissionArgs(false)).toEqual({ enable: false });
    expect(buildLocationPermissionArgs(true, "es")).toEqual({ enable: true, lang: "es" });
    expect(buildLocationPermissionArgs(undefined, "en")).toEqual({ lang: "en" });
    expect(buildLocationPermissionArgs(true, null)).toEqual({ enable: true });
  });

  it("trims the camera destination batch, blank reads null", () => {
    // I8 (c): the top bar shows «va a {lote}»; blank means no
    // destination (the native bar shows only the mode pill).
    expect(normalizeBatchName("  AGN 1912  ")).toBe("AGN 1912");
    expect(normalizeBatchName(null)).toBeNull();
    expect(normalizeBatchName(undefined)).toBeNull();
    expect(normalizeBatchName("")).toBeNull();
    expect(normalizeBatchName("   ")).toBeNull();
    expect(normalizeBatchName(42)).toBeNull();
  });
});
