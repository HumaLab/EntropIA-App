import { describe, expect, it, vi } from "vitest";
import {
  OverlayController,
  isEditorState,
  isViewerState,
  type OverlayHistoryAdapter,
} from "./overlay-history";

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

/** Minimal fake history: push/replace/back mutate a stack; popstate is
 * delivered by calling the controller's handlePopstate directly. URLs are
 * tracked so sibling navigation (photo swipe) can assert single-entry
 * replaceState behavior. */
function fakeHistory(
  current: unknown = null,
  currentUrl = "#/lote/b1",
): {
  adapter: OverlayHistoryAdapter;
  pushed: unknown[];
  replaced: { state: unknown; url?: string }[];
  backs: number;
  current: () => unknown;
  currentUrl: () => string;
  depth: () => number;
} {
  const stack: { state: unknown; url: string }[] = [{ state: current, url: currentUrl }];
  let index = 0;
  const pushed: unknown[] = [];
  const replaced: { state: unknown; url?: string }[] = [];
  let backs = 0;
  return {
    pushed,
    replaced,
    get backs() {
      return backs;
    },
    current: () => stack[index].state,
    currentUrl: () => stack[index].url,
    depth: () => stack.length,
    adapter: {
      pushState: (state: unknown, _title: string, url?: string): void => {
        stack.splice(index + 1);
        stack.push({ state, url: url ?? stack[index].url });
        index = stack.length - 1;
        pushed.push(state);
      },
      replaceState: (state: unknown, _title: string, url?: string): void => {
        stack[index] = { state, url: url ?? stack[index].url };
        replaced.push({ state, url });
      },
      back: (): void => {
        backs += 1;
        if (index > 0) index -= 1;
      },
      peekState: () => stack[index].state,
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

  it("viewer→editor handoff replaces the viewer entry (no dead press)", () => {
    const history = fakeHistory();
    const viewerClose = vi.fn();
    const viewer = new OverlayController(history.adapter, {
      marker: VIEWER,
      isOwnState: isViewer,
      onClose: viewerClose,
      drain: vi.fn(okDrain),
    });
    viewer.mount();
    expect(history.depth()).toBe(2);
    // The viewer unmounts for the handoff without popping: its entry
    // stays on top for the editor to take over.
    const editorClose = vi.fn();
    const editor = new OverlayController(history.adapter, {
      marker: EDITOR,
      isOwnState: isEditor,
      replaceWhen: isViewer,
      onClose: editorClose,
      drain: vi.fn(okDrain),
    });
    editor.mount();
    // Exactly one overlay entry: the viewer entry became the editor.
    expect(history.depth()).toBe(2);
    expect(history.pushed).toEqual([VIEWER]);
    expect(history.current()).toEqual(EDITOR);
  });

  it("sibling navigation keeps exactly one viewer entry across swipes", async () => {
    const history = fakeHistory(null, "#/foto/a");
    const onClose = vi.fn();
    const viewer = new OverlayController(history.adapter, {
      marker: VIEWER,
      isOwnState: isViewer,
      onClose,
      drain: vi.fn(okDrain),
    });
    viewer.mount();
    expect(history.depth()).toBe(2);
    expect(viewer.siblingNavigate("#/foto/b")).toBe(true);
    expect(viewer.siblingNavigate("#/foto/c")).toBe(true);
    // Swipes replace the URL in place: no stacked entries.
    expect(history.depth()).toBe(2);
    expect(history.current()).toEqual(VIEWER);
    expect(history.currentUrl()).toBe("#/foto/c");
    // One back closes the viewer; the next back leaves the photo.
    history.adapter.back();
    await viewer.handlePopstate();
    expect(onClose).toHaveBeenCalledTimes(1);
    expect(history.currentUrl()).toBe("#/foto/a");
  });

  it("editor swipe keeps one entry and the remount adopts it", () => {
    const history = fakeHistory(null, "#/foto/a");
    const firstClose = vi.fn();
    const first = new OverlayController(history.adapter, {
      marker: EDITOR,
      isOwnState: isEditor,
      replaceWhen: isViewer,
      onClose: firstClose,
      drain: vi.fn(okDrain),
    });
    first.mount();
    expect(history.depth()).toBe(2);
    expect(first.siblingNavigate("#/foto/b")).toBe(true);
    expect(history.depth()).toBe(2);
    expect(history.currentUrl()).toBe("#/foto/b");
    // The keyed PageEditor remounts on the new photo: it adopts the
    // replaced entry instead of stacking another one.
    const secondClose = vi.fn();
    const second = new OverlayController(history.adapter, {
      marker: EDITOR,
      isOwnState: isEditor,
      replaceWhen: isViewer,
      onClose: secondClose,
      drain: vi.fn(okDrain),
    });
    second.mount();
    expect(history.depth()).toBe(2);
    expect(history.pushed).toEqual([EDITOR]);
    expect(history.current()).toEqual(EDITOR);
    expect(history.currentUrl()).toBe("#/foto/b");
  });

  it("shared predicates match only their own overlay state", () => {
    expect(isEditorState(EDITOR)).toBe(true);
    expect(isEditorState(VIEWER)).toBe(false);
    expect(isEditorState(null)).toBe(false);
    expect(isViewerState(VIEWER)).toBe(true);
    expect(isViewerState(EDITOR)).toBe(false);
    expect(isViewerState(null)).toBe(false);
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
