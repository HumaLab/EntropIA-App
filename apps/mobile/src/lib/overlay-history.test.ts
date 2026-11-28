import { describe, expect, it, vi } from "vitest";
import { OverlayController, type OverlayHistoryAdapter } from "./overlay-history";

const EDITOR = { editor: true };
const VIEWER = { viewer: true };

const isEditor = (state: unknown): boolean =>
  typeof state === "object" &&
  state !== null &&
  (state as { editor?: unknown }).editor === true;

const isViewer = (state: unknown): boolean =>
  typeof state === "object" &&
  state !== null &&
  (state as { viewer?: unknown }).viewer === true;

/** Minimal fake history: push/back mutate a stack; popstate is
 * delivered by calling the controller's handlePopstate directly. */
function fakeHistory(current: unknown = null): {
  adapter: OverlayHistoryAdapter;
  pushed: unknown[];
  backs: number;
  current: () => unknown;
} {
  const stack: unknown[] = [current];
  let index = 0;
  const pushed: unknown[] = [];
  let backs = 0;
  return {
    pushed,
    get backs() {
      return backs;
    },
    current: () => stack[index],
    adapter: {
      pushState: (state: unknown, _title: string): void => {
        stack.splice(index + 1);
        stack.push(state);
        index = stack.length - 1;
        pushed.push(state);
      },
      back: (): void => {
        backs += 1;
        if (index > 0) index -= 1;
      },
      peekState: () => stack[index],
    },
  };
}

const okDrain = (): Promise<boolean> => Promise.resolve(true);
const failDrain = (): Promise<boolean> => Promise.resolve(false);

describe("OverlayController", () => {
  it("pushes an editor entry on mount", () => {
    const history = fakeHistory();
    const onClose = vi.fn();
    const drain = vi.fn(okDrain);
    const overlay = new OverlayController(history.adapter, {
      marker: EDITOR,
      isOwnState: isEditor,
      onClose,
      drain,
    });
    overlay.mount();
    expect(history.pushed).toEqual([EDITOR]);
    expect(history.backs).toBe(0);
    expect(onClose).not.toHaveBeenCalled();
  });

  it("adopts an existing own entry on remount instead of pushing", () => {
    const history = fakeHistory(EDITOR);
    const onClose = vi.fn();
    const drain = vi.fn(okDrain);
    const overlay = new OverlayController(history.adapter, {
      marker: EDITOR,
      isOwnState: isEditor,
      onClose,
      drain,
    });
    overlay.mount();
    expect(history.pushed).toEqual([]);
  });

  it("a system back (popstate) drains the autosave before closing", async () => {
    const history = fakeHistory();
    const onClose = vi.fn();
    const drain = vi.fn(okDrain);
    const overlay = new OverlayController(history.adapter, {
      marker: EDITOR,
      isOwnState: isEditor,
      onClose,
      drain,
    });
    overlay.mount();
    await overlay.handlePopstate();
    expect(drain).toHaveBeenCalledTimes(1);
    expect(onClose).toHaveBeenCalledTimes(1);
    // The browser already popped: no extra back.
    expect(history.backs).toBe(0);
  });

  it("«Listo» drains, pops its entry and never closes twice", async () => {
    const history = fakeHistory();
    const onClose = vi.fn();
    const drain = vi.fn(okDrain);
    const overlay = new OverlayController(history.adapter, {
      marker: EDITOR,
      isOwnState: isEditor,
      onClose,
      drain,
    });
    overlay.mount();
    expect(await overlay.requestClose()).toBe(true);
    expect(drain).toHaveBeenCalledTimes(1);
    expect(history.backs).toBe(1);
    expect(onClose).toHaveBeenCalledTimes(1);
    // The popstate produced by our own back() is consumed, not a
    // second close.
    await overlay.handlePopstate();
    expect(onClose).toHaveBeenCalledTimes(1);
    expect(drain).toHaveBeenCalledTimes(1);
  });

  it("a failed drain on system back restores the entry: the edit is never lost", async () => {
    const history = fakeHistory();
    const onClose = vi.fn();
    const drain = vi.fn(failDrain);
    const overlay = new OverlayController(history.adapter, {
      marker: EDITOR,
      isOwnState: isEditor,
      onClose,
      drain,
    });
    overlay.mount();
    const pushes = history.pushed.length;
    await overlay.handlePopstate();
    expect(drain).toHaveBeenCalledTimes(1);
    expect(onClose).not.toHaveBeenCalled();
    // The popped entry is restored so the editor stays open and the
    // next back retries instead of losing the edit.
    expect(history.pushed.length).toBe(pushes + 1);
    expect(history.current()).toEqual(EDITOR);
  });

  it("a failed drain on «Listo» keeps the editor open without popping", async () => {
    const history = fakeHistory();
    const onClose = vi.fn();
    const drain = vi.fn(failDrain);
    const overlay = new OverlayController(history.adapter, {
      marker: EDITOR,
      isOwnState: isEditor,
      onClose,
      drain,
    });
    overlay.mount();
    expect(await overlay.requestClose()).toBe(false);
    expect(history.backs).toBe(0);
    expect(onClose).not.toHaveBeenCalled();
  });

  it("nested viewer/editor: back closes the editor first, then the viewer", async () => {
    const history = fakeHistory();
    const viewerClose = vi.fn();
    const viewerDrain = vi.fn(okDrain);
    const viewer = new OverlayController(history.adapter, {
      marker: VIEWER,
      isOwnState: isViewer,
      onClose: viewerClose,
      drain: viewerDrain,
    });
    viewer.mount();
    const editorClose = vi.fn();
    const editorDrain = vi.fn(okDrain);
    const editor = new OverlayController(history.adapter, {
      marker: EDITOR,
      isOwnState: isEditor,
      onClose: editorClose,
      drain: editorDrain,
    });
    editor.mount();
    expect(history.pushed).toEqual([VIEWER, EDITOR]);

    // First back: only the top (editor) handles it.
    history.adapter.back();
    await editor.handlePopstate();
    expect(editorDrain).toHaveBeenCalledTimes(1);
    expect(editorClose).toHaveBeenCalledTimes(1);
    expect(viewerDrain).not.toHaveBeenCalled();
    expect(viewerClose).not.toHaveBeenCalled();

    // Second back: the viewer underneath closes.
    history.adapter.back();
    await viewer.handlePopstate();
    expect(viewerClose).toHaveBeenCalledTimes(1);
  });

  it("ignores a second close once dismissed", async () => {
    const history = fakeHistory();
    const onClose = vi.fn();
    const drain = vi.fn(okDrain);
    const overlay = new OverlayController(history.adapter, {
      marker: EDITOR,
      isOwnState: isEditor,
      onClose,
      drain,
    });
    overlay.mount();
    expect(await overlay.requestClose()).toBe(true);
    expect(await overlay.requestClose()).toBe(false);
    expect(drain).toHaveBeenCalledTimes(1);
    expect(onClose).toHaveBeenCalledTimes(1);
  });
});
