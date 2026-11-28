/**
 * T15 S6 interview playback fallback. After a restart the recPath setting
 * may be missing (the app died before the stop registered it) while the
 * registered audio FileRow survived. This helper prefers the live recPath
 * and falls back to the confined store resolver, so the <audio> tag gets
 * a working asset URL without touching the original recording.
 */

import { convertFileSrc } from "@tauri-apps/api/core";
import { resolveFilePath } from "./store";
import type { FileRow } from "./store";

export type InterviewAudioFile = Pick<FileRow, "relPath">;

/**
 * Resolves the playable asset URL for an interview. Returns null when
 * neither source yields a URL; never throws and never modifies files.
 */
export async function resolveInterviewAudioSrc(
  itemId: string,
  recPath: string | null,
  audioFile: InterviewAudioFile | null,
): Promise<string | null> {
  if (recPath && recPath.length > 0) {
    try {
      return convertFileSrc(recPath);
    } catch {
      return null;
    }
  }
  if (!audioFile) return null;
  try {
    const absolute = await resolveFilePath(itemId, audioFile.relPath);
    return convertFileSrc(absolute);
  } catch {
    return null;
  }
}
