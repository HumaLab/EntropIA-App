import { beforeEach, describe, expect, it, vi } from "vitest";

const invokeMock = vi.fn();

vi.mock("@tauri-apps/api/core", () => ({
  invoke: (...args: unknown[]) => invokeMock(...args),
}));

import { repairInterviewAudio, resolveFilePath, unconfirmReceipt } from "./store";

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

describe("repairInterviewAudio (T32 S6)", () => {
  it("calls store_repair_interview_audio with snake_case args", async () => {
    invokeMock.mockResolvedValueOnce({ detached: true, sharedWith: ["a"], keptBy: "a" });
    const report = await repairInterviewAudio("item-b");
    expect(invokeMock).toHaveBeenCalledWith("store_repair_interview_audio", {
      item_id: "item-b",
    });
    expect(report.detached).toBe(true);
    expect(report.keptBy).toBe("a");
  });

  it("propagates the backend rejection", async () => {
    invokeMock.mockRejectedValueOnce(new Error("item not found"));
    await expect(repairInterviewAudio("missing")).rejects.toThrow("item not found");
  });
});

describe("unconfirmReceipt (T28 S7)", () => {
  it("calls store_unconfirm_receipt with snake_case args", async () => {
    invokeMock.mockResolvedValueOnce({ id: "e1", confirmedAt: null });
    const record = await unconfirmReceipt("e1");
    expect(invokeMock).toHaveBeenCalledWith("store_unconfirm_receipt", {
      export_id: "e1",
    });
    expect(record.confirmedAt).toBeNull();
  });

  it("propagates the backend rejection for unknown exports", async () => {
    invokeMock.mockRejectedValueOnce(new Error("export not found"));
    await expect(unconfirmReceipt("missing")).rejects.toThrow("export not found");
  });
});
