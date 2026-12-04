/**
 * One-shot «language saved» notice for Ajustes (S3 regression: the banner
 * never showed).
 *
 * `App.svelte` wraps its screens in `{#key langCur}`, so switching the
 * language remounts `SettingsScreen` and its local `languageSaved` state
 * is lost with the old instance. This module-level flag is armed before
 * the switch and consumed once by the next mount, so the banner shows in
 * the NEW language after the remount and never reappears on later visits.
 */

let pending = false;

/** Arm the notice: call before the language switch remounts the app. */
export function markLanguageSavedNotice(): void {
  pending = true;
}

/**
 * Consume the notice once: the first mount after the switch gets `true`
 * (show the banner), every later mount gets `false`.
 */
export function consumeLanguageSavedNotice(): boolean {
  if (!pending) return false;
  pending = false;
  return true;
}
