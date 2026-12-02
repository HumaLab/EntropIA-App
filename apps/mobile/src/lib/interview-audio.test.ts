import { beforeEach, describe, expect, it, vi } from "vitest";

const invokeMock = vi.fn();
const convertMock = vi.fn((path: string) => `asset://${path}`);

vi.mock("@tauri-apps/api/core", () => ({
  invoke: (...args: unknown[]) => invokeMock(...args),
  convertFileSrc: (path: string) => convertMock(path),
}));

import { createAudioSrcTracker, resolveInterviewAudioSrc, shouldShowInterviewPlayer } from "./interview-audio";

beforeEach(() => {
  invokeMock.mockReset();
  convertMock.mockClear();
  convertMock.mockImplementation((path: string) => `asset://${path}`);
});

describe("resolveInterviewAudioSrc (T32 S6 owned row only)", () => {
  it("resolves the owned registered row through the confined resolver", async () => {
    invokeMock.mockResolvedValueOnce("/abs/files/recordings/reg.aac");
    const src = await resolveInterviewAudioSrc("item-1", { relPath: "recordings/reg.aac" });
    expect(invokeMock).toHaveBeenCalledWith("store_resolve_file", {
      item_id: "item-1",
      rel_path: "recordings/reg.aac",
    });
    expect(src).toBe("asset:///abs/files/recordings/reg.aac");
  });

  it("returns null (never a saved path) when the owned row is unresolvable (JD-A-010)", async () => {
    invokeMock.mockRejectedValueOnce(new Error("file is not registered to this item"));
    const src = await resolveInterviewAudioSrc("item-b", { relPath: "recordings/foreign.aac" });
    expect(src).toBeNull();
    // No URL is ever built from anything but the item's own resolved row.
    expect(convertMock).not.toHaveBeenCalled();
  });

  it("returns null without touching the store when there is no audio row", async () => {
    expect(await resolveInterviewAudioSrc("item-1", null)).toBeNull();
    expect(invokeMock).not.toHaveBeenCalled();
  });

  it("returns null when convertFileSrc throws (never throws)", async () => {
    invokeMock.mockResolvedValueOnce("/abs/files/recordings/reg.aac");
    convertMock.mockImplementationOnce(() => {
      throw new Error("forbidden");
    });
    expect(await resolveInterviewAudioSrc("item-1", { relPath: "recordings/reg.aac" })).toBeNull();
  });
});

describe("shouldShowInterviewPlayer (T32 S7 every owned-audio state plays)", () => {
  it("shows the player for pending, granted and denied when this interview owns an audio row", () => {
    expect(shouldShowInterviewPlayer("pending", true)).toBe(true);
    expect(shouldShowInterviewPlayer("granted", true)).toBe(true);
    expect(shouldShowInterviewPlayer("denied", true)).toBe(true);
  });

  it("hides the player when there is no owned audio row", () => {
    expect(shouldShowInterviewPlayer("pending", false)).toBe(false);
    expect(shouldShowInterviewPlayer("granted", false)).toBe(false);
    expect(shouldShowInterviewPlayer("denied", false)).toBe(false);
  });

  it("hides the player for unknown or missing consent status", () => {
    expect(shouldShowInterviewPlayer(null, true)).toBe(false);
    expect(shouldShowInterviewPlayer(undefined, true)).toBe(false);
    expect(shouldShowInterviewPlayer("archived", true)).toBe(false);
  });
});

function deferred<T>(): { promise: Promise<T>; resolve: (value: T) => void } {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((done) => {
    resolve = done;
  });
  return { promise, resolve };
}

describe("createAudioSrcTracker (T32 S6 re-resolve on every row change)", () => {
  it("resolves when an audio row appears for the same item (JD-A-002 / JD-B-003)", async () => {
    const resolve = vi.fn(async (_id: string, rel: string) => `asset://${rel}`);
    const tracker = createAudioSrcTracker(resolve);
    const applied: (string | null)[] = [];
    // Fresh pending interview: no row yet.
    await tracker.update("item-1", null, () => true, (src) => applied.push(src));
    expect(resolve).not.toHaveBeenCalled();
    // Stop/adoption registered the row and refresh() re-rendered.
    await tracker.update("item-1", "recordings/a.aac", () => true, (src) => applied.push(src));
    expect(resolve).toHaveBeenCalledWith("item-1", "recordings/a.aac");
    expect(applied.at(-1)).toBe("asset://recordings/a.aac");
  });

  it("does not re-resolve an unchanged (item, row) pair", async () => {
    const resolve = vi.fn(async (_id: string, rel: string) => `asset://${rel}`);
    const tracker = createAudioSrcTracker(resolve);
    await tracker.update("item-1", "recordings/a.aac", () => true, () => {});
    await tracker.update("item-1", "recordings/a.aac", () => true, () => {});
    expect(resolve).toHaveBeenCalledOnce();
  });

  it("drops a superseded resolution that finishes late (JD-A-011)", async () => {
    const slowA = deferred<string | null>();
    const resolve = vi.fn((id: string) =>
      id === "item-a" ? slowA.promise : Promise.resolve("asset://b.aac"),
    );
    const tracker = createAudioSrcTracker(resolve);
    let audioSrc: string | null = null;
    const apply = (src: string | null): void => {
      audioSrc = src;
    };
    const pendingA = tracker.update("item-a", "recordings/a.aac", () => true, apply);
    await tracker.update("item-b", "recordings/b.aac", () => true, apply);
    expect(audioSrc).toBe("asset://b.aac");
    slowA.resolve("asset://a.aac");
    await pendingA;
    expect(audioSrc).toBe("asset://b.aac");
  });

  it("never applies when the screen moved on during the await", async () => {
    const resolve = vi.fn(async () => "asset://a.aac");
    const tracker = createAudioSrcTracker(resolve);
    const apply = vi.fn();
    await tracker.update("item-a", "recordings/a.aac", () => false, apply);
    // Only the synchronous reset to null ran; the late URL never lands.
    expect(apply).toHaveBeenCalledTimes(1);
    expect(apply).toHaveBeenCalledWith(null, true);
  });

  it("clears the source synchronously when the row goes away", async () => {
    const resolve = vi.fn(async () => "asset://a.aac");
    const tracker = createAudioSrcTracker(resolve);
    const applied: (string | null)[] = [];
    await tracker.update("item-a", "recordings/a.aac", () => true, (src) => applied.push(src));
    await tracker.update("item-a", null, () => true, (src) => applied.push(src));
    expect(applied.at(-1)).toBeNull();
  });
});
