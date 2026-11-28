import { beforeEach, describe, expect, it, vi } from "vitest";

const invokeMock = vi.fn();

vi.mock("@tauri-apps/api/core", () => ({
  invoke: (...args: unknown[]) => invokeMock(...args),
}));

import { resolveFilePath } from "./store";

beforeEach(() => {
  invokeMock.mockReset();
});

describe("resolveFilePath (T15 S6)", () => {
  it("calls store_resolve_file with snake_case args", async () => {
    invokeMock.mockResolvedValueOnce("/abs/files/recordings/a.aac");
    const abs = await resolveFilePath("item-1", "recordings/a.aac");
    expect(invokeMock).toHaveBeenCalledWith("store_resolve_file", {
      item_id: "item-1",
      rel_path: "recordings/a.aac",
    });
    expect(abs).toBe("/abs/files/recordings/a.aac");
  });

  it("propagates the backend rejection for unknown files", async () => {
    invokeMock.mockRejectedValueOnce(new Error("file is not registered to this item"));
    await expect(resolveFilePath("item-1", "recordings/missing.aac")).rejects.toThrow(
      "file is not registered to this item",
    );
  });
});
