import { describe, expect, it, vi } from "vitest";
import {
  EditAutosaver,
  bindDrainOnHide,
  type AutosaveStatus,
} from "./edit-autosave";

const sleep = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms));

function statuses(log: AutosaveStatus[]): (s: AutosaveStatus) => void {
  return (s) => {
    log.push(s);
  };
}

describe("EditAutosaver", () => {
  it("debounces rapid requests into a single run with the latest value", async () => {
    const run = vi.fn(async (_value: number) => {});
    const log: AutosaveStatus[] = [];
    const saver = new EditAutosaver<number>(
      { run, onStatus: statuses(log) },
      { debounceMs: 20 },
    );
    saver.request(1);
    saver.request(2);
    saver.request(3);
    expect(run).not.toHaveBeenCalled();
    await sleep(80);
    expect(run).toHaveBeenCalledTimes(1);
    expect(run).toHaveBeenCalledWith(3);
    expect(log).toContain("saving");
    expect(log[log.length - 1]).toBe("saved");
  });

  it("never runs two edits at once and coalesces changes made while saving", async () => {
    let release!: () => void;
    const gate = new Promise<void>((resolve) => {
      release = resolve;
    });
    const seen: number[] = [];
    let concurrent = 0;
    let maxConcurrent = 0;
    const run = vi.fn(async (value: number) => {
      concurrent += 1;
      maxConcurrent = Math.max(maxConcurrent, concurrent);
      seen.push(value);
      await gate;
      concurrent -= 1;
    });
    const saver = new EditAutosaver<number>({ run }, { debounceMs: 20 });
    saver.request(1);
    await sleep(60);
    expect(run).toHaveBeenCalledTimes(1);
    // While the first edit is in flight, two more arrive: only the
    // latest may run next, and only after the first finishes.
    saver.request(2);
    saver.request(3);
    await sleep(60);
    expect(run).toHaveBeenCalledTimes(1);
    release();
    await sleep(60);
    expect(run).toHaveBeenCalledTimes(2);
    expect(seen).toEqual([1, 3]);
    expect(maxConcurrent).toBe(1);
    expect(saver.status).toBe("saved");
  });

  it("reports errors and retries the last value on demand", async () => {
    const run = vi
      .fn(async (_value: number) => {})
      .mockRejectedValueOnce(new Error("no hay señal"));
    const log: AutosaveStatus[] = [];
    const saver = new EditAutosaver<number>(
      { run, onStatus: statuses(log) },
      { debounceMs: 20 },
    );
    saver.request(7);
    await sleep(80);
    expect(saver.status).toBe("error");
    expect(log).toContain("error");
    expect(saver.lastError).toBe("no hay señal");
    run.mockResolvedValueOnce(undefined);
    saver.retry();
    await sleep(80);
    expect(run).toHaveBeenCalledTimes(2);
    expect(run).toHaveBeenLastCalledWith(7);
    expect(saver.status).toBe("saved");
  });

  it("cancels a pending debounced save", async () => {
    const run = vi.fn(async (_value: number) => {});
    const saver = new EditAutosaver<number>({ run }, { debounceMs: 20 });
    saver.request(1);
    saver.cancel();
    await sleep(80);
    expect(run).not.toHaveBeenCalled();
    expect(saver.status).toBe("idle");
  });

  // R7c R3-002: «Listo» flushes instead of cancelling: a rotation followed
  // by Listo within the debounce window must still be saved, exactly once.
  it("drains the pending value now instead of dropping it", async () => {
    const run = vi.fn(async (_value: number) => {});
    const saver = new EditAutosaver<number>({ run }, { debounceMs: 500 });
    saver.request(1);
    // No waiting for the debounce: Listo flushes immediately.
    expect(await saver.drain()).toBe(true);
    expect(run).toHaveBeenCalledTimes(1);
    expect(run).toHaveBeenCalledWith(1);
    expect(saver.status).toBe("saved");
  });

  it("drain waits out an in-flight save and its coalesced follow-up", async () => {
    let release!: () => void;
    const gate = new Promise<void>((resolve) => {
      release = resolve;
    });
    const seen: number[] = [];
    const run = vi.fn(async (value: number) => {
      seen.push(value);
      await gate;
    });
    const saver = new EditAutosaver<number>({ run }, { debounceMs: 10 });
    saver.request(1);
    await sleep(50);
    expect(run).toHaveBeenCalledTimes(1);
    saver.request(2);
    const draining = saver.drain();
    release();
    expect(await draining).toBe(true);
    expect(seen).toEqual([1, 2]);
    expect(saver.status).toBe("saved");
  });

  it("drain reports failure so Listo stays open with the error", async () => {
    const run = vi.fn(async (_value: number) => {
      throw new Error("sin señal");
    });
    const saver = new EditAutosaver<number>({ run }, { debounceMs: 10 });
    saver.request(1);
    expect(await saver.drain()).toBe(false);
    expect(saver.status).toBe("error");
    expect(saver.lastError).toBe("sin señal");
  });

  // R7c R3-004: one latest-wins pending slot. A failed value never replays
  // behind a newer gesture, and retry runs only the latest value once.
  it("a gesture that lands mid-save wins over the failed value", async () => {
    let release!: () => void;
    const gate = new Promise<void>((resolve) => {
      release = resolve;
    });
    const run = vi.fn(async (value: number) => {
      await gate;
      if (value === 1) throw new Error("corte");
    });
    const saver = new EditAutosaver<number>({ run }, { debounceMs: 10 });
    saver.request(1);
    await sleep(50);
    saver.request(2);
    release();
    await sleep(80);
    // The first save failed; the newer gesture is the only pending value.
    expect(saver.status).toBe("error");
    expect(run).toHaveBeenCalledTimes(1);
    saver.retry();
    await sleep(80);
    expect(run).toHaveBeenCalledTimes(2);
    expect(run).toHaveBeenLastCalledWith(2);
    expect(saver.status).toBe("saved");
    await sleep(60);
    // No stale replay of the failed value behind the newer one.
    expect(run).toHaveBeenCalledTimes(2);
  });

  it("a new gesture after a failure replaces the pending value", async () => {
    const run = vi.fn(async (_value: number) => {});
    run.mockRejectedValueOnce(new Error("corte"));
    const saver = new EditAutosaver<number>({ run }, { debounceMs: 20 });
    saver.request(1);
    await sleep(80);
    expect(saver.status).toBe("error");
    saver.request(2);
    saver.retry();
    await sleep(80);
    // The failed value never replays: only the newest gesture is saved.
    expect(run).toHaveBeenCalledTimes(2);
    expect(run).toHaveBeenLastCalledWith(2);
    expect(saver.status).toBe("saved");
  });

  it("retry after a failure saves the failed value exactly once", async () => {
    const run = vi.fn(async (_value: number) => {});
    run.mockRejectedValueOnce(new Error("corte"));
    const saver = new EditAutosaver<number>({ run }, { debounceMs: 20 });
    saver.request(7);
    await sleep(80);
    expect(saver.status).toBe("error");
    saver.retry();
    await sleep(80);
    expect(run).toHaveBeenCalledTimes(2);
    expect(run).toHaveBeenLastCalledWith(7);
    expect(saver.status).toBe("saved");
    await sleep(60);
    expect(run).toHaveBeenCalledTimes(2);
  });
});

describe("bindDrainOnHide", () => {
  function fakeSource(): {
    source: {
      visibilityState: string;
      addEventListener: (type: string, listener: () => void) => void;
      removeEventListener: (type: string, listener: () => void) => void;
    };
    emit: () => void;
  } {
    const listeners = new Map<string, Set<() => void>>();
    return {
      source: {
        visibilityState: "visible",
        addEventListener: (type: string, listener: () => void): void => {
          let set = listeners.get(type);
          if (!set) {
            set = new Set();
            listeners.set(type, set);
          }
          set.add(listener);
        },
        removeEventListener: (type: string, listener: () => void): void => {
          listeners.get(type)?.delete(listener);
        },
      },
      emit: (): void => {
        for (const listener of listeners.get("visibilitychange") ?? []) listener();
      },
    };
  }

  it("drains the pending autosave when the app is paused (hidden)", async () => {
    const { source, emit } = fakeSource();
    const drain = vi.fn(async () => true);
    const unbind = bindDrainOnHide(source, { drain });
    source.visibilityState = "hidden";
    emit();
    await sleep(10);
    expect(drain).toHaveBeenCalledTimes(1);
    unbind();
  });

  it("ignores visibility changes while visible", async () => {
    const { source, emit } = fakeSource();
    const drain = vi.fn(async () => true);
    const unbind = bindDrainOnHide(source, { drain });
    source.visibilityState = "visible";
    emit();
    await sleep(10);
    expect(drain).not.toHaveBeenCalled();
    unbind();
  });

  it("stops draining after unbind", async () => {
    const { source, emit } = fakeSource();
    const drain = vi.fn(async () => true);
    const unbind = bindDrainOnHide(source, { drain });
    unbind();
    source.visibilityState = "hidden";
    emit();
    await sleep(10);
    expect(drain).not.toHaveBeenCalled();
  });
});
