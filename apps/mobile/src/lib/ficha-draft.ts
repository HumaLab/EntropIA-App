/**
 * Pure ficha-draft helpers (T15 P1): keep a user's in-progress ficha
 * values across silent revision-only refreshes and merge a later save
 * over fresher stored fields.
 *
 * The form snapshots the opened values as its baseline. A background
 * auto-correct (`registerFile`/`addEdited`) bumps `item.revision`
 * without touching the ficha, and the silent reload swaps `item` — the
 * form must keep the typed draft then, and on save overlay only the
 * touched fields onto the fresh stored metadata so a newer stored
 * field the user never touched survives.
 */

/** One participant row as held by the form (names allow pseudonyms). */
export interface ParticipantDraft {
  name: string;
  role: string;
}

/** Form string values keyed by ficha field. */
export type FichaValues = Record<string, string>;

/**
 * Fields whose current value differs from the baseline snapshot.
 * Compares the union of keys so added/removed entries count too.
 */
export function touchedFields(
  initial: Readonly<Record<string, unknown>>,
  current: Readonly<Record<string, unknown>>,
): string[] {
  const keys = new Set([...Object.keys(initial), ...Object.keys(current)]);
  const out: string[] = [];
  for (const key of keys) {
    if (initial[key] !== current[key]) out.push(key);
  }
  return out;
}

/** True when two participant lists differ in length or any row. */
export function areParticipantsDirty(
  initial: readonly ParticipantDraft[],
  current: readonly ParticipantDraft[],
): boolean {
  if (initial.length !== current.length) return true;
  return initial.some(
    (row, index) =>
      row.name !== current[index]?.name || row.role !== current[index]?.role,
  );
}

/**
 * True when the draft holds anything worth keeping: a changed value, a
 * changed participant row, or a staged «Confirmar». A clean form may
 * freely reset to the fresh item.
 */
export function isDraftDirty(
  baselineValues: Readonly<Record<string, unknown>>,
  values: Readonly<Record<string, unknown>>,
  baselineParticipants: readonly ParticipantDraft[],
  participants: readonly ParticipantDraft[],
  confirmed: readonly string[],
): boolean {
  if (confirmed.length > 0) return true;
  if (touchedFields(baselineValues, values).length > 0) return true;
  return areParticipantsDirty(baselineParticipants, participants);
}

/**
 * Whether the form should reset its draft to the fresh item: always on
 * an item switch, otherwise only when the form is clean. A dirty draft
 * on the same item survives a revision-only refresh (never discard
 * user-typed values).
 */
export function shouldResetDraft(
  baselineId: string,
  nextId: string,
  dirty: boolean,
): boolean {
  if (baselineId !== nextId) return true;
  return !dirty;
}

/**
 * Overlay only the touched fields onto the fresh stored metadata.
 * Untouched fields keep the stored value verbatim (arrays such as a
 * newer stored `subject` list survive); touched fields take the typed
 * string, including `""` when the user deliberately emptied the field
 * (the normalizer later drops empties). Never mutates its inputs.
 */
export function mergeTouchedIntoStored(
  stored: Readonly<Record<string, unknown>>,
  baseline: Readonly<Record<string, unknown>>,
  current: Readonly<Record<string, unknown>>,
): Record<string, unknown> {
  const merged: Record<string, unknown> = { ...stored };
  for (const field of touchedFields(baseline, current)) {
    merged[field] = current[field];
  }
  return merged;
}
