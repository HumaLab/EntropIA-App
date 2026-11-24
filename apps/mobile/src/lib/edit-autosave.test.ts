import { describe, expect, it, vi } from "vitest";
import { EditAutosaver, type AutosaveStatus } from "./edit-autosave";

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
});
