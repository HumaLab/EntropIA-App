import { describe, expect, it } from "vitest";
import {
  formatLabel,
  formatMegabytes,
  formatMegapixels,
  formatResolution,
  gpsLabel,
  methodFromName,
  methodLabel,
} from "./photo-ui";

describe("method label", () => {
  it("labels each capture method in Spanish", () => {
    expect(methodLabel("camerax")).toBe("CameraX");
    expect(methodLabel("system")).toBe("Cámara del sistema");
    expect(methodLabel("mlkit")).toBe("Escáner ML Kit");
    expect(methodLabel("other")).toBe("Otra");
  });

  it("labels each capture method in English when asked", () => {
    expect(methodLabel("camerax", "en")).toBe("CameraX");
    expect(methodLabel("system", "en")).toBe("System camera");
    expect(methodLabel("mlkit", "en")).toBe("ML Kit scanner");
    expect(methodLabel("other", "en")).toBe("Other");
  });

  it("derives the method from the filename prefix", () => {
    expect(methodFromName("camerax-20261124-120000-abcd.jpg")).toBe("camerax");
    expect(methodFromName("system-20261124-120000-abcd.jpg")).toBe("system");
    expect(methodFromName("mlkit-20261124-120000-abcd.jpg")).toBe("mlkit");
    expect(methodFromName("random.jpg")).toBe("other");
  });

  it("maps T3/T4 captures and edits to CameraX", () => {
    expect(methodFromName("doc-20261124-120000-001.jpg")).toBe("camerax");
    expect(methodFromName("photo-20261124-120000-abcd.jpg")).toBe("camerax");
    expect(methodFromName("edit-20261124-120000-abc123.jpg")).toBe("camerax");
  });
});

describe("photo formatting", () => {
  it("formats MB with one decimal", () => {
    expect(formatMegabytes(0)).toBe("0.0 MB");
    expect(formatMegabytes(1048576)).toBe("1.0 MB");
    expect(formatMegabytes(4210331)).toBe("4.0 MB");
  });

  it("formats resolution or a dash when unknown", () => {
    expect(formatResolution(4000, 3000)).toBe("4000 × 3000");
    expect(formatResolution(0, 0)).toBe("—");
    expect(formatResolution(-1, 3000)).toBe("—");
  });

  it("formats megapixels with one decimal", () => {
    expect(formatMegapixels(12)).toBe("12.0 MP");
    expect(formatMegapixels(0)).toBe("0.0 MP");
  });

  it("labels the sniffed format in Spanish", () => {
    expect(formatLabel("jpeg")).toBe("JPEG");
    expect(formatLabel("heic")).toBe("HEIC");
    expect(formatLabel("other")).toBe("Otro");
  });

  it("labels the sniffed format in English when asked", () => {
    expect(formatLabel("jpeg", "en")).toBe("JPEG");
    expect(formatLabel("heic", "en")).toBe("HEIC");
    expect(formatLabel("other", "en")).toBe("Other");
  });

  it("labels GPS as sí/no", () => {
    expect(gpsLabel(true)).toBe("sí");
    expect(gpsLabel(false)).toBe("no");
  });

  it("labels GPS as yes/no in English when asked", () => {
    expect(gpsLabel(true, "en")).toBe("yes");
    expect(gpsLabel(false, "en")).toBe("no");
  });
});
