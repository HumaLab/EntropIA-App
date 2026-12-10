import { beforeEach, describe, expect, it, vi } from "vitest";

const invokeMock = vi.fn();

vi.mock("@tauri-apps/api/core", () => ({
  invoke: (...args: unknown[]) => invokeMock(...args),
}));

import {
  PENDING_DELETES_KEY,
  isPending,
  listPending,
  parsePendingList,
  recoverPendingDeletes,
  resetPendingForTests,
  schedulePendingDelete,
  serializePendingList,
  subscribePending,
  undoPendingDelete,
  visibleCountForBatch,
} from "./pending-deletes";
import { currentSnack, resetSnackForTests } from "./snackbar";

function storedJson(): string | null {
  const writes = invokeMock.mock.calls.filter(
    (call) =>
      call[0] === "store_set_setting" &&
      (call[1] as { key?: string } | undefined)?.key === PENDING_DELETES_KEY,
  );
  if (writes.length === 0) return null;
  return (writes[writes.length - 1][1] as { value: string }).value;
}

beforeEach(() => {
  vi.useFakeTimers();
  invokeMock.mockReset();
  resetSnackForTests();
  resetPendingForTests();
  // Reads default to "no pending deletes stored yet".
  invokeMock.mockImplementation((command: string) => {
    if (command === "store_get_setting") return Promise.resolve(null);
    if (command === "store_set_setting") return Promise.resolve();
    return Promise.reject(new Error(`unexpected invoke ${command}`));
  });
});

describe("pending-deletes persistence (I2 S14)", () => {
  it("round-trips records through JSON", () => {
    const raw = serializePendingList([
      { kind: "item", id: "a", label: "Acta", createdAt: "2026-01-01T00:00:00.000Z" },
      { kind: "page", id: "b", label: "Página 1", createdAt: "2026-01-02T00:00:00.000Z" },
    ]);
    const parsed = parsePendingList(raw);
    expect(parsed).toHaveLength(2);
    expect(parsed[0]).toMatchObject({ kind: "item", id: "a", label: "Acta" });
  });

  it("ignores garbage: null, invalid JSON and malformed entries", () => {
    expect(parsePendingList(null)).toEqual([]);
    expect(parsePendingList("no-json{")).toEqual([]);
    expect(parsePendingList(JSON.stringify([{ kind: "item" }]))).toEqual([]);
    expect(parsePendingList(JSON.stringify([{ kind: "batch", id: "x", label: "L" }]))).toEqual([]);
    expect(parsePendingList(JSON.stringify("hello"))).toEqual([]);
  });

  it("schedule persists the record under the settings store key", async () => {
    await schedulePendingDelete("item", "item-1", "Acta 014", () => Promise.resolve());
    const raw = storedJson();
    expect(raw).not.toBeNull();
    expect(parsePendingList(raw)).toMatchObject([
      { kind: "item", id: "item-1", label: "Acta 014" },
    ]);
  });
});

describe("schedule hides and offers undo (I2 S14)", () => {
  it("marks the record pending and shows the snackbar", async () => {
    await schedulePendingDelete("page", "page-9", "Página 2", () => Promise.resolve());
    expect(isPending("page", "page-9")).toBe(true);
    expect(isPending("page", "other")).toBe(false);
    expect(currentSnack()?.hasUndo).toBe(true);
    expect(currentSnack()?.message).toContain("Página 2");
  });

  it("notifies pending subscribers so screens can filter", async () => {
    const seen: string[][] = [];
    const unsubscribe = subscribePending((records) => {
      seen.push(records.map((record) => `${record.kind}:${record.id}`));
    });
    try {
      await schedulePendingDelete("item", "i-1", "Foto", () => Promise.resolve());
      expect(seen[seen.length - 1]).toEqual(["item:i-1"]);
    } finally {
      unsubscribe();
    }
  });

  it("double-schedule of the same kind+id is idempotent: one record, one delete", async () => {
    let runs = 0;
    const run = () => {
      runs += 1;
      return Promise.resolve();
    };
    await schedulePendingDelete("item", "dup", "Foto", run);
    await schedulePendingDelete("item", "dup", "Foto", run);
    expect(listPending()).toHaveLength(1);
    await vi.advanceTimersByTimeAsync(10000);
    expect(runs).toBe(1);
    expect(isPending("item", "dup")).toBe(false);
  });
});

describe("undo removes the record without deleting (I2 S14)", () => {
  it("undo clears pending state, skips the delete and confirms «Se deshizo»", async () => {
    let runs = 0;
    await schedulePendingDelete("item", "u-1", "Acta 014", () => {
      runs += 1;
      return Promise.resolve();
    });
    expect(await undoPendingDelete("item", "u-1")).toBe(true);
    expect(runs).toBe(0);
    expect(isPending("item", "u-1")).toBe(false);
    expect(parsePendingList(storedJson())).toEqual([]);
    // The undo confirmation carries no further undo of its own.
    expect(currentSnack()?.message).toContain("deshizo");
    expect(currentSnack()?.hasUndo).toBe(false);
    // The original expiry timer is gone: nothing runs later.
    await vi.advanceTimersByTimeAsync(20000);
    expect(runs).toBe(0);
  });

  it("undo of an unknown record is a no-op", async () => {
    expect(await undoPendingDelete("item", "missing")).toBe(false);
    expect(currentSnack()).toBeNull();
  });

  it("undo after expiry finds nothing to undo", async () => {
    await schedulePendingDelete("item", "gone", "Foto", () => Promise.resolve());
    await vi.advanceTimersByTimeAsync(10000);
    expect(await undoPendingDelete("item", "gone")).toBe(false);
  });
});

describe("expiry runs the real delete (I2 S14)", () => {
  it("runs the scheduled delete after 10 s and clears the record", async () => {
    const deleted: string[] = [];
    await schedulePendingDelete("model", "ocr", "Lector de texto", () => {
      deleted.push("ocr");
      return Promise.resolve();
    });
    expect(deleted).toEqual([]);
    await vi.advanceTimersByTimeAsync(10000);
    expect(deleted).toEqual(["ocr"]);
    expect(isPending("model", "ocr")).toBe(false);
    expect(parsePendingList(storedJson())).toEqual([]);
  });

  it("a failing delete still clears the pending mark so the item reappears", async () => {
    await schedulePendingDelete("item", "bad", "Foto", () =>
      Promise.reject(new Error("db locked")),
    );
    await vi.advanceTimersByTimeAsync(10000);
    expect(isPending("item", "bad")).toBe(false);
    expect(parsePendingList(storedJson())).toEqual([]);
  });
});

describe("recover completes deletes left by an app kill (I2 S14)", () => {
  it("runs every persisted record in order through the caller executors", async () => {
    invokeMock.mockImplementation((command: string) => {
      if (command === "store_get_setting") {
        return Promise.resolve(
          serializePendingList([
            { kind: "item", id: "i-1", label: "A", createdAt: "2026-01-01T00:00:00.000Z" },
            { kind: "page", id: "p-1", label: "B", createdAt: "2026-01-02T00:00:00.000Z" },
            { kind: "model", id: "m-1", label: "C", createdAt: "2026-01-03T00:00:00.000Z" },
          ]),
        );
      }
      if (command === "store_set_setting") return Promise.resolve();
      return Promise.reject(new Error(`unexpected invoke ${command}`));
    });
    const order: string[] = [];
    const result = await recoverPendingDeletes({
      item: (id) => {
        order.push(`item:${id}`);
        return Promise.resolve();
      },
      page: (id) => {
        order.push(`page:${id}`);
        return Promise.resolve();
      },
      model: (id) => {
        order.push(`model:${id}`);
        return Promise.resolve();
      },
    });
    expect(order).toEqual(["item:i-1", "page:p-1", "model:m-1"]);
    expect(result).toEqual({ completed: 3, failed: 0 });
    expect(listPending()).toEqual([]);
    expect(parsePendingList(storedJson())).toEqual([]);
  });

  it("a failing executor does not stop the remaining recoveries", async () => {
    invokeMock.mockImplementation((command: string) => {
      if (command === "store_get_setting") {
        return Promise.resolve(
          serializePendingList([
            { kind: "item", id: "i-1", label: "A", createdAt: "2026-01-01T00:00:00.000Z" },
            { kind: "item", id: "i-2", label: "B", createdAt: "2026-01-02T00:00:00.000Z" },
          ]),
        );
      }
      if (command === "store_set_setting") return Promise.resolve();
      return Promise.reject(new Error(`unexpected invoke ${command}`));
    });
    const kept: string[] = [];
    const result = await recoverPendingDeletes({
      item: (id) =>
        id === "i-1" ? Promise.reject(new Error("gone")) : (kept.push(id), Promise.resolve()),
      page: () => Promise.resolve(),
      model: () => Promise.resolve(),
    });
    expect(kept).toEqual(["i-2"]);
    expect(result).toEqual({ completed: 1, failed: 1 });
    expect(listPending()).toEqual([]);
  });

  it("recovers nothing when the store holds nothing", async () => {
    const calls: string[] = [];
    const result = await recoverPendingDeletes({
      item: (id) => {
        calls.push(id);
        return Promise.resolve();
      },
      page: () => Promise.resolve(),
      model: () => Promise.resolve(),
    });
    expect(calls).toEqual([]);
    expect(result).toEqual({ completed: 0, failed: 0 });
  });
});

describe("empty labels survive recovery (T37 verifier scenario)", () => {
  it("schedule falls back to the id so the record is not dropped on recovery", async () => {
    const ran: string[] = [];
    await schedulePendingDelete("item", "i-empty", "", () => {
      ran.push("item:i-empty");
      return Promise.resolve();
    });
    const raw = storedJson();
    expect(raw).not.toBeNull();
    expect(parsePendingList(raw)).toHaveLength(1);
    // Simulate the app kill: recovery reads back the persisted JSON.
    const persisted = raw as string;
    invokeMock.mockImplementation((command: string) => {
      if (command === "store_get_setting") return Promise.resolve(persisted);
      if (command === "store_set_setting") return Promise.resolve();
      return Promise.reject(new Error(`unexpected invoke ${command}`));
    });
    const result = await recoverPendingDeletes({
      item: (id) => {
        ran.push(`item:${id}`);
        return Promise.resolve();
      },
      page: () => Promise.resolve(),
      model: () => Promise.resolve(),
    });
    expect(ran).toContain("item:i-empty");
    expect(result.completed).toBeGreaterThanOrEqual(1);
  });

  it("parse keeps hand-written empty-label rows instead of dropping them", () => {
    const raw = serializePendingList([
      { kind: "item", id: "x", label: "", createdAt: "2026-01-01T00:00:00.000Z" },
    ]);
    expect(parsePendingList(raw)).toHaveLength(1);
  });
});

describe("recovery merges with session marks (T37)", () => {
  it("runs stored records without dropping in-memory schedules", async () => {
    const ran: string[] = [];
    await schedulePendingDelete("item", "sess-1", "Sesi\u00f3n", () => {
      ran.push("item:sess-1");
      return Promise.resolve();
    });
    invokeMock.mockImplementation((command: string) => {
      if (command === "store_get_setting") {
        return Promise.resolve(
          serializePendingList([
            { kind: "page", id: "stored-1", label: "Guardada", createdAt: "2026-01-01T00:00:00.000Z" },
          ]),
        );
      }
      if (command === "store_set_setting") return Promise.resolve();
      return Promise.reject(new Error(`unexpected invoke ${command}`));
    });
    const result = await recoverPendingDeletes({
      item: (id) => {
        ran.push(`item:${id}`);
        return Promise.resolve();
      },
      page: (id) => {
        ran.push(`page:${id}`);
        return Promise.resolve();
      },
      model: () => Promise.resolve(),
    });
    expect(ran).toContain("page:stored-1");
    expect(result).toEqual({ completed: 1, failed: 0 });
    // The live session schedule survives the merge (its own snackbar
    // timer still owns it) instead of being overwritten away.
    expect(isPending("item", "sess-1")).toBe(true);
    expect(listPending().map((record) => `${record.kind}:${record.id}`)).toEqual([
      "item:sess-1",
    ]);
  });
});

describe("batch attribution for counts (T37)", () => {  it("persists the batch id with the record and round-trips it", async () => {
    await schedulePendingDelete("item", "i-b", "Foto", () => Promise.resolve(), "batch-7");
    const raw = storedJson();
    expect(raw).not.toBeNull();
    expect(parsePendingList(raw)).toMatchObject([{ kind: "item", id: "i-b", batchId: "batch-7" }]);
  });

  it("records without a batch id still parse (legacy rows)", () => {
    expect(
      parsePendingList(
        serializePendingList([{ kind: "item", id: "x", label: "L", createdAt: "t" }]),
      ),
    ).toMatchObject([{ kind: "item", id: "x" }]);
  });
});

describe("visibleCountForBatch (T37: rows and sheet guard filter pending)", () => {
  const records = [
    { kind: "item", id: "a", label: "A", createdAt: "t", batchId: "b1" },
    { kind: "item", id: "b", label: "B", createdAt: "t", batchId: "b2" },
    { kind: "item", id: "c", label: "", createdAt: "t" },
    { kind: "page", id: "p", label: "P", createdAt: "t", batchId: "b1" },
  ] as const;

  it("subtracts only that batch's pending item deletes", () => {
    expect(visibleCountForBatch(1, [...records], "b1")).toBe(0);
    expect(visibleCountForBatch(3, [...records], "b1")).toBe(2);
    expect(visibleCountForBatch(1, [...records], "b2")).toBe(0);
    expect(visibleCountForBatch(5, [...records], "b9")).toBe(5);
  });

  it("never goes negative and tolerates garbage counts", () => {
    expect(visibleCountForBatch(0, [...records], "b1")).toBe(0);
    expect(visibleCountForBatch(Number.NaN, [...records], "b1")).toBe(0);
  });
});
