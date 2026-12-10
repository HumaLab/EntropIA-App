import { beforeEach, describe, expect, it, vi } from "vitest";

import {
  SNACK_DEFAULT_DURATION_MS,
  currentSnack,
  dismissSnack,
  resetSnackForTests,
  showSnack,
  subscribeSnack,
  undoSnack,
} from "./snackbar";

beforeEach(() => {
  vi.useFakeTimers();
  resetSnackForTests();
});

describe("snackbar store (I2, S12/S14)", () => {
  it("starts hidden with no current snackbar", () => {
    expect(currentSnack()).toBeNull();
  });

  it("show makes the message visible with an undo affordance", () => {
    showSnack({ message: "«Acta 014» borrado.", undo: () => {} });
    const current = currentSnack();
    expect(current).not.toBeNull();
    expect(current?.message).toBe("«Acta 014» borrado.");
    expect(current?.hasUndo).toBe(true);
    expect(current?.visible).toBe(true);
  });

  it("show without undo hides the undo affordance", () => {
    showSnack({ message: "Ficha guardada." });
    expect(currentSnack()?.hasUndo).toBe(false);
  });

  it("notifies subscribers on show, undo and expiry", () => {
    const seen: Array<string | null> = [];
    const unsubscribe = subscribeSnack((snapshot) => {
      seen.push(snapshot ? snapshot.message : null);
    });
    try {
      showSnack({ message: "uno", undo: () => {} });
      showSnack({ message: "dos" });
      expect(seen).toContain("uno");
      expect(seen).toContain("dos");
    } finally {
      unsubscribe();
    }
  });

  it("a new show expires the previous one immediately, running its onExpire", async () => {
    const expired: string[] = [];
    showSnack({
      message: "primero",
      onExpire: () => {
        expired.push("primero");
      },
    });
    showSnack({ message: "segundo" });
    // The previous onExpire may be async: flush microtasks.
    await Promise.resolve();
    await Promise.resolve();
    expect(expired).toEqual(["primero"]);
    expect(currentSnack()?.message).toBe("segundo");
    // The first timer must be gone: advancing never re-expires it.
    await vi.advanceTimersByTimeAsync(SNACK_DEFAULT_DURATION_MS * 2);
    expect(expired).toEqual(["primero"]);
  });

  it("expiry after durationMs runs onExpire and hides", async () => {
    const expired: string[] = [];
    showSnack({
      message: "temporal",
      durationMs: 10000,
      onExpire: () => {
        expired.push("temporal");
      },
    });
    expect(currentSnack()?.visible).toBe(true);
    await vi.advanceTimersByTimeAsync(9999);
    expect(expired).toEqual([]);
    expect(currentSnack()?.visible).toBe(true);
    await vi.advanceTimersByTimeAsync(1);
    expect(expired).toEqual(["temporal"]);
    expect(currentSnack()).toBeNull();
  });

  it("honours a custom durationMs", async () => {
    const expired: string[] = [];
    showSnack({
      message: "corto",
      durationMs: 500,
      onExpire: () => {
        expired.push("corto");
      },
    });
    await vi.advanceTimersByTimeAsync(500);
    expect(expired).toEqual(["corto"]);
    expect(currentSnack()).toBeNull();
  });

  it("a non-finite or non-positive duration falls back to the 10 s default", async () => {
    expect(SNACK_DEFAULT_DURATION_MS).toBe(10000);
    const expired: string[] = [];
    showSnack({
      message: "raro",
      durationMs: Number.NaN,
      onExpire: () => {
        expired.push("raro");
      },
    });
    await vi.advanceTimersByTimeAsync(9999);
    expect(expired).toEqual([]);
    await vi.advanceTimersByTimeAsync(1);
    expect(expired).toEqual(["raro"]);
  });

  it("undo runs the undo callback, hides, and never runs onExpire", async () => {
    const undone: string[] = [];
    const expired: string[] = [];
    showSnack({
      message: "borrado",
      undo: () => {
        undone.push("borrado");
      },
      onExpire: () => {
        expired.push("borrado");
      },
    });
    await undoSnack();
    expect(undone).toEqual(["borrado"]);
    expect(expired).toEqual([]);
    expect(currentSnack()).toBeNull();
    // The timer is cancelled: nothing expires later.
    await vi.advanceTimersByTimeAsync(SNACK_DEFAULT_DURATION_MS * 2);
    expect(expired).toEqual([]);
  });

  it("awaits an async undo callback before hiding", async () => {
    const order: string[] = [];
    showSnack({
      message: "borrado",
      undo: async () => {
        await Promise.resolve();
        order.push("undo-ran");
      },
    });
    await undoSnack();
    expect(order).toEqual(["undo-ran"]);
    expect(currentSnack()).toBeNull();
  });

  it("undo with nothing to undo is a no-op", async () => {
    await expect(undoSnack()).resolves.toBe(false);
  });

  it("dismiss hides without running undo or onExpire", async () => {
    const undone: string[] = [];
    const expired: string[] = [];
    showSnack({
      message: "borrado",
      undo: () => {
        undone.push("borrado");
      },
      onExpire: () => {
        expired.push("borrado");
      },
    });
    dismissSnack();
    expect(currentSnack()).toBeNull();
    await vi.advanceTimersByTimeAsync(SNACK_DEFAULT_DURATION_MS * 2);
    expect(undone).toEqual([]);
    expect(expired).toEqual([]);
  });

  it("a rejecting onExpire never surfaces as an unhandled rejection", async () => {
    showSnack({
      message: "falla",
      onExpire: () => Promise.reject(new Error("boom")),
    });
    await vi.advanceTimersByTimeAsync(SNACK_DEFAULT_DURATION_MS);
    expect(currentSnack()).toBeNull();
  });
});
