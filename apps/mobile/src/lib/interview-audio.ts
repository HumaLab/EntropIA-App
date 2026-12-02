/**
 * T15 S6 interview playback source, T32 S6 ownership rules.
 *
 * The <audio> tag plays ONLY this item's own registered audio row,
 * resolved through the confined store resolver (which rejects rows owned
 * by another item). There is no fallback to a saved recording path: a
 * stale per-interview setting may name another interview's file, and
 * `convertFileSrc` builds a URL without checking ownership (JD-A-010).
 * Never throws and never modifies files.
 */

import { convertFileSrc } from "@tauri-apps/api/core";
import { resolveFilePath } from "./store";
import type { FileRow } from "./store";

export type InterviewAudioFile = Pick<FileRow, "relPath">;

/** Playable asset URL of the item's own audio row, or null. */
export async function resolveInterviewAudioSrc(
  itemId: string,
  audioFile: InterviewAudioFile | null,
): Promise<string | null> {
  if (!audioFile) return null;
  try {
    const absolute = await resolveFilePath(itemId, audioFile.relPath);
    return convertFileSrc(absolute);
  } catch {
    return null;
  }
}

/** Consent states that own a listenable interview recording. */
export type InterviewConsentStatus = "pending" | "granted" | "denied";

/**
 * T32 S7: every state where this interview owns a registered audio row
 * shows a player (pending keeps its listen-first gate in the screen,
 * granted and denied play back through native controls; denied stays
 * locked, so playback never implies export). Only a real owned row
 * qualifies — never a saved path, never another item's file.
 */
export function shouldShowInterviewPlayer(
  status: string | null | undefined,
  hasOwnedAudio: boolean,
): boolean {
  if (!hasOwnedAudio) return false;
  return status === "pending" || status === "granted" || status === "denied";
}

export type AudioRowResolver = (itemId: string, relPath: string) => Promise<string | null>;

export interface AudioSrcTracker {
  /**
   * Called whenever the screen's (item id, audio row) pair may have
   * changed. A changed pair clears the source synchronously
   * (`apply(null, pending)`, pending while a row is being resolved) and,
   * when a row exists, resolves it; the URL (or null) lands
   * only if this is still the latest request AND `isCurrent()` holds
   * after the await. An unchanged pair is a no-op.
   */
  update(
    itemId: string,
    relPath: string | null,
    isCurrent: () => boolean,
    apply: (src: string | null, pending: boolean) => void,
  ): Promise<void>;
}

/**
 * T32 S6 (JD-A-002 / JD-A-011 / JD-B-003): the source must follow the
 * audio row, not the init that happened to see one. A stop or an
 * adoption registers the row on the same item id, so resolving once at
 * init left the player without a source; a late resolution for a
 * previous item must never overwrite the current one.
 */
export function createAudioSrcTracker(
  resolve: AudioRowResolver = (itemId, relPath) =>
    resolveInterviewAudioSrc(itemId, { relPath }),
): AudioSrcTracker {
  let token = 0;
  let lastKey: string | null = null;
  return {
    async update(itemId, relPath, isCurrent, apply) {
      const key = `${itemId}\u0000${relPath ?? ""}`;
      if (key === lastKey) return;
      lastKey = key;
      const mine = ++token;
      apply(null, relPath !== null);
      if (relPath === null) return;
      const src = await resolve(itemId, relPath);
      if (mine !== token || !isCurrent()) return;
      apply(src, false);
    },
  };
}
