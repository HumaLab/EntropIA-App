import { beforeEach, describe, expect, it, vi } from "vitest";

const invokeMock = vi.fn();
const convertMock = vi.fn((path: string) => `asset://${path}`);

vi.mock("@tauri-apps/api/core", () => ({
  invoke: (...args: unknown[]) => invokeMock(...args),
  convertFileSrc: (path: string) => convertMock(path),
}));

import { resolveInterviewAudioSrc } from "./interview-audio";

beforeEach(() => {
  invokeMock.mockReset();
  convertMock.mockClear();
  convertMock.mockImplementation((path: string) => `asset://${path}`);
});

describe("resolveInterviewAudioSrc (T15 S6 fallback)", () => {
  it("prefers the live recPath and never hits the store", async () => {
    const src = await resolveInterviewAudioSrc("item-1", "/abs/rec.aac", {
      relPath: "recordings/reg.aac",
    });
    expect(src).toBe("asset:///abs/rec.aac");
    expect(invokeMock).not.toHaveBeenCalled();
  });

  it("falls back to the registered audio row via the confined resolver", async () => {
    invokeMock.mockResolvedValueOnce("/abs/files/recordings/reg.aac");
    const src = await resolveInterviewAudioSrc("item-1", null, {
      relPath: "recordings/reg.aac",
    });
    expect(invokeMock).toHaveBeenCalledWith("store_resolve_file", {
      item_id: "item-1",
      rel_path: "recordings/reg.aac",
    });
    expect(src).toBe("asset:///abs/files/recordings/reg.aac");
  });

  it("treats an empty recPath as missing and uses the registered row", async () => {
    invokeMock.mockResolvedValueOnce("/abs/files/recordings/reg.aac");
    const src = await resolveInterviewAudioSrc("item-1", "", {
      relPath: "recordings/reg.aac",
    });
    expect(invokeMock).toHaveBeenCalledOnce();
    expect(src).toBe("asset:///abs/files/recordings/reg.aac");
  });

  it("returns null when neither a recPath nor a registered row exists", async () => {
    expect(await resolveInterviewAudioSrc("item-1", null, null)).toBeNull();
    expect(invokeMock).not.toHaveBeenCalled();
  });

  it("returns null when the store rejects the file (never throws)", async () => {
    invokeMock.mockRejectedValueOnce(new Error("file is not registered to this item"));
    const src = await resolveInterviewAudioSrc("item-1", null, {
      relPath: "recordings/foreign.aac",
    });
    expect(src).toBeNull();
  });

  it("returns null when convertFileSrc rejects the recPath", async () => {
    convertMock.mockImplementationOnce(() => {
      throw new Error("forbidden");
    });
    const src = await resolveInterviewAudioSrc("item-1", "/abs/outside.aac", null);
    expect(src).toBeNull();
    expect(invokeMock).not.toHaveBeenCalled();
  });
});
