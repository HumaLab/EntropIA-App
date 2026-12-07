/**
 * T42 S7 pure helpers behind the «Reconocer texto» panel (documents:
 * per-page `Más` menu; photos: photo menu when wired).
 *
 * The panel runs recognition on the page's current image — the edited
 * file when it exists, else the original — which is the same image
 * the viewer shows. Everything stateful (model catalog, saved text,
 * clipboard) stays in the component; only this decision is pure
 * so it pins in `ocr.test.ts` like `editor-correct.ts` does.
 */

import { OCR_FAST_MODEL_ID } from "./models";

/** Minimal file shape the source decision needs (mirrors `FileRow`). */
export interface OcrSourceFile {
  role: string;
  relPath: string;
}

/**
 * Native path to recognize: the edited file when it exists, else the
 * original. Null when the target carries no image at all.
 */
export function resolveOcrSourcePath(files: readonly OcrSourceFile[]): string | null {
  return (
    files.find((file) => file.role === "edited")?.relPath ??
    files.find((file) => file.role === "original")?.relPath ??
    null
  );
}

/**
 * T51 S7 true when the saved text came from the automatic fast model
 * (`"ocr-fast"`): the panel shows the auto note next to it, and a
 * later automatic run may replace it (the queue still skips text from
 * the full model). Null (nothing saved) is never auto text.
 */
export function isAutoRecognizedText(saved: { modelId: string } | null): boolean {
  return saved?.modelId === OCR_FAST_MODEL_ID;
}

/** Decision input for the one-tap run: everything the panel learns on
 * open (D2: never automatic at capture, only the user's menu tap sets
 * `autoRun` on the panel). */
export interface AutoRunOnOpen {
  installed: boolean;
  hasSavedText: boolean;
  busy: boolean;
}

/**
 * True only when the menu tap itself should start recognition: the OCR
 * model is installed AND the target has no saved text (saved text just
 * shows, never re-runs; a missing model shows the Modelos hint).
 */
export function shouldAutoRunOnOpen(state: AutoRunOnOpen): boolean {
  return state.installed && !state.hasSavedText && !state.busy;
}


