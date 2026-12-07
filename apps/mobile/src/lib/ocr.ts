/**
 * T42 S7 pure helpers behind the «Reconocer texto» panel (documents:
 * per-page `Más` menu; photos: photo menu when wired).
 *
 * The panel runs recognition on the page's current image — the edited
 * file when it exists, else the original — which is the same image
 * the viewer shows. Everything stateful (model catalog, saved text,
 * clipboard) stays in the component; only these decisions are pure
 * so they pin in `ocr.test.ts` like `editor-correct.ts` does.
 */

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

/** Panel action state: installed / missing model / busy / saved text. */
export type OcrActionState = "missing" | "idle" | "busy" | "saved";

export interface OcrActionInput {
  installed: boolean;
  busy: boolean;
  savedText: string | null;
}

/**
 * Which action the panel offers: a missing model wins over everything
 * (the panel shows the Modelos hint), then the busy run, then the
 * saved text, else the first-time recognize.
 */
export function ocrActionState({ installed, busy, savedText }: OcrActionInput): OcrActionState {
  if (!installed) return "missing";
  if (busy) return "busy";
  if (savedText != null && savedText.length > 0) return "saved";
  return "idle";
}
