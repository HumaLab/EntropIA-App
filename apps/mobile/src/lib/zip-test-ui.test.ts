import { describe, expect, it } from "vitest";
import {
  formatDuration,
  formatGigabytes,
  formatHeapMegabytes,
  payloadSummary,
  saveSummary,
  zipSummary,
  type TestPayloadReport,
  type TestSaveReport,
  type TestZipReport,
} from "./zip-test-ui";

describe("GB formatting", () => {
  it("formats bytes as GB with one decimal", () => {
    expect(formatGigabytes(0)).toBe("0.0 GB");
    expect(formatGigabytes(1073741824)).toBe("1.0 GB");
    expect(formatGigabytes(4831838208)).toBe("4.5 GB");
  });

  it("formats heap bytes as MB with one decimal", () => {
    expect(formatHeapMegabytes(0)).toBe("0.0 MB");
    expect(formatHeapMegabytes(1048576)).toBe("1.0 MB");
    expect(formatHeapMegabytes(33554432)).toBe("32.0 MB");
  });

  it("formats durations in Spanish", () => {
    expect(formatDuration(0)).toBe("0 s");
    expect(formatDuration(45000)).toBe("45 s");
    expect(formatDuration(192000)).toBe("3 min 12 s");
  });
});

describe("zip summaries", () => {
  const payload: TestPayloadReport = {
    filesCount: 9,
    totalBytes: 4831838208,
    elapsedMs: 120000,
    freeBeforeBytes: 22548578304,
    freeAfterBytes: 17716740100,
  };

  it("summarizes the generated payload in Spanish", () => {
    const text = payloadSummary(payload);
    expect(text).toContain("9 archivos");
    expect(text).toContain("4.5 GB");
    expect(text).toContain("21.0 GB");
  });

  it("summarizes the built zip with heap and free space", () => {
    const report: TestZipReport = {
      entries: 9,
      zipBytes: 4831966000,
      elapsedMs: 300000,
      peakHeapBytes: 33554432,
      freeBeforeBytes: 17716740100,
      freeAfterBytes: 12884773800,
      path: "/data/user/0/com.entropia.app/cache/export/zip-test.zip",
    };
    const text = zipSummary(report);
    expect(text).toContain("9 entradas");
    expect(text).toContain("32.0 MB");
    expect(text).toContain("16.5 GB");
    expect(text).toContain("12.0 GB");
  });

  it("summarizes the saved zip", () => {
    const report: TestSaveReport = { bytesWritten: 4831966000, elapsedMs: 180000 };
    const text = saveSummary(report);
    expect(text).toContain("4.5 GB");
    expect(text).toContain("3 min 0 s");
  });
});
