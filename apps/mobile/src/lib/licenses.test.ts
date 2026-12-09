import { describe, expect, it } from "vitest";

import { THIRD_PARTY_LICENSES } from "./licenses";

describe("third-party licenses entry (T8 S6a fix A4)", () => {
  it("lists the MakeACopy raster with repo, commit and license", () => {
    const entry = THIRD_PARTY_LICENSES.find((item) => item.id === "makeacopy-raster");
    expect(entry).toBeDefined();
    expect(entry!.project).toMatch(/MakeACopy/);
    expect(entry!.repository).toBe("https://github.com/egdels/makeacopy");
    expect(entry!.commit).toBe("a72a7cfd9edeec888f6d02efad4f74790fc80777");
    expect(entry!.license).toBe("Apache-2.0");
    expect(entry!.notice.length).toBeGreaterThan(0);
  });

  it("bundles the full Apache-2.0 text offline", async () => {
    const { APACHE_2_0_TEXT } = await import("./licenses");
    expect(APACHE_2_0_TEXT).toMatch(/Apache License/);
    expect(APACHE_2_0_TEXT).toMatch(/Version 2\.0, January 2004/);
    expect(APACHE_2_0_TEXT).toMatch(/END OF TERMS AND CONDITIONS/);
  });
});

/** T6 S3/S6: the four transcription models ship their notices. */
describe("transcription model licenses", () => {
  const byId = (id: string) => THIRD_PARTY_LICENSES.find((entry) => entry.id === id);

  it("lists Moonshine streaming tiny-es (MIT, moonshine-ai)", () => {
    const entry = byId("moonshine-streaming-tiny-es");
    expect(entry).toBeDefined();
    expect(entry!.project).toMatch(/Moonshine/);
    expect(entry!.repository).toBe(
      "https://huggingface.co/Masterx/moonshine-streaming-tiny-es-ONNX",
    );
    expect(entry!.commit).toBe("8779ea4b55053cb4ed0343399e2f30d02ba2f994");
    expect(entry!.license).toBe("MIT");
    expect(entry!.notice.length).toBeGreaterThan(0);
  });

  it("lists Silero VAD v5 (MIT)", () => {
    const entry = byId("silero-vad-v5");
    expect(entry).toBeDefined();
    expect(entry!.repository).toBe("https://github.com/snakers4/silero-vad");
    expect(entry!.commit).toBe("5cd2ba54db059f961e7545d4f211b44f005a6dfb");
    expect(entry!.license).toBe("MIT");
    expect(entry!.notice.length).toBeGreaterThan(0);
  });

  it("lists pyannote segmentation 3.0 (MIT)", () => {
    const entry = byId("pyannote-segmentation-3");
    expect(entry).toBeDefined();
    expect(entry!.repository).toBe(
      "https://huggingface.co/csukuangfj/sherpa-onnx-pyannote-segmentation-3-0",
    );
    expect(entry!.commit).toBe("9403a6902bb58e3d5ae8c7e77c3422de279db2e0");
    expect(entry!.license).toBe("MIT");
    expect(entry!.notice.length).toBeGreaterThan(0);
  });

  it("lists WeSpeaker ResNet34 (Apache-2.0)", () => {
    const entry = byId("wespeaker-resnet34");
    expect(entry).toBeDefined();
    expect(entry!.repository).toBe("https://github.com/wenet-e2e/wespeaker");
    expect(entry!.commit).toBe("resnet34");
    expect(entry!.license).toBe("Apache-2.0");
    expect(entry!.notice.length).toBeGreaterThan(0);
  });
});
