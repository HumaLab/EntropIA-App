/**
 * One-shot «language saved» notice for Ajustes: the banner never showed
 * because `App.svelte` wraps its screens in `{#key langCur}`, so
 * switching the language remounts `SettingsScreen` and its local
 * `languageSaved` state is lost with the old instance. This module-level
 * flag is armed with the target language before the switch and consumed
 * once by the next mount, so the banner shows in the NEW language after
 * the remount and never reappears on later visits.
 */

import type { Lang } from "./i18n";

let pendingFor: Lang | null = null;

/** Arm the notice for the target language. */
export function markLanguageSavedNotice(next: Lang): void {
  pendingFor = next;
}

/** Disarm a notice that must not show (e.g. a failed switch). */
export function clearLanguageSavedNotice(): void {
  pendingFor = null;
}

/**
 * Consume the notice once for a mount in `current`: the banner shows
 * only when the runtime language actually matches the armed target, so
 * a failed switch can never show success. Always one-shot, match or not.
 */
export function consumeLanguageSavedNotice(current: Lang): boolean {
  const show = pendingFor !== null && pendingFor === current;
  pendingFor = null;
  return show;
}
