/**
 * I1 S13 theme preference («Sigue al sistema + opción en Ajustes»).
 * Pure preference logic (unit-tested here); the DOM application and
 * the OS-scheme listener are thin guarded wrappers so tests never
 * need a browser.
 *
 * Persistence mirrors the language setting (`settings.ts` /
 * `i18n.ts loadLanguage`): the store setting is the source of truth,
 * a localStorage copy keeps the pre-paint inline script and offline
 * startups in sync.
 */

import { getSetting, setSetting } from "./store";

/** Follow-the-system default, like the language Spanish fallback. */
export type ThemePreference = "system" | "light" | "dark";

/** Concrete scheme applied to the document. */
export type ResolvedTheme = "light" | "dark";

/** Store key for the preference (sibling of the `language` key). */
export const THEME_SETTING_KEY = "theme";

/** Local cache for the pre-paint script (sibling of `entropia.lang`). */
export const THEME_STORAGE_KEY = "entropia.theme";

/**
 * Status/nav bar color per scheme, written to
 * `<meta name="theme-color">` so the Android system bars follow the
 * app theme. Values match the `--bg` token of each scheme.
 */
export const THEME_META_COLORS: Record<ResolvedTheme, string> = {
  dark: "#07080c",
  light: "#f3f4f8",
};

/** Lenient parse: only the two explicit schemes survive. */
export function parseThemePreference(raw: string | null | undefined): ThemePreference {
  if (raw === "light" || raw === "dark") return raw;
  return "system";
}

/** Resolve a preference against the OS scheme. */
export function resolveTheme(preference: ThemePreference, systemDark: boolean): ResolvedTheme {
  if (preference === "light") return "light";
  if (preference === "dark") return "dark";
  return systemDark ? "dark" : "light";
}

/** Status/nav bar color for a resolved scheme. */
export function themeMetaColor(resolved: ResolvedTheme): string {
  return THEME_META_COLORS[resolved];
}

/** Current OS scheme; false (light) when matchMedia is unavailable. */
export function currentSystemDark(): boolean {
  try {
    if (typeof window !== "undefined" && typeof window.matchMedia === "function") {
      return window.matchMedia("(prefers-color-scheme: dark)").matches;
    }
    return false;
  } catch {
    return false;
  }
}

/**
 * T37: notify the Android system bars of every scheme change.
 * `MainActivity` registers an `EntropiaTheme` JavascriptInterface
 * (`ThemeBridge.onTheme`); this calls it best-effort so icons always
 * contrast with the bar — cold start, Ajustes switch and rotation —
 * without a plugin command and without polling. No-ops without a
 * bridge (desktop, plain `vite dev`) or without a DOM.
 */
export function notifyNativeTheme(resolved: ResolvedTheme): void {
  try {
    if (typeof window === "undefined") return;
    const bridge = (
      window as unknown as { EntropiaTheme?: { onTheme?: unknown } }
    ).EntropiaTheme;
    const onTheme = bridge?.onTheme;
    if (typeof onTheme === "function") {
      (onTheme as (theme: string) => void)(resolved);
    }
  } catch {
    // Best-effort only: the bars keep their last-applied appearance.
  }
}

/**
 * Apply a resolved scheme: `documentElement.dataset.theme` (the CSS
 * selector), the `theme-color` meta (Android bars) and `colorScheme`
 * (native form controls / scrollbars). No-ops without a DOM.
 */
export function applyTheme(resolved: ResolvedTheme): void {
  try {
    if (typeof document !== "undefined") {
      document.documentElement.dataset.theme = resolved;
      document.documentElement.style.colorScheme = resolved;
      const meta = document.querySelector('meta[name="theme-color"]');
      if (meta) meta.setAttribute("content", themeMetaColor(resolved));
    }
  } catch {
    // Non-DOM runtimes (unit tests) only exercise the pure helpers.
  }
  notifyNativeTheme(resolved);
}

/**
 * Follow OS-scheme changes; the caller re-resolves its preference.
 * Returns an unsubscribe; no-ops (empty unsubscribe) without matchMedia.
 */
export function watchSystemTheme(onChange: (systemDark: boolean) => void): () => void {
  try {
    if (typeof window === "undefined" || typeof window.matchMedia !== "function") {
      return () => {};
    }
    const query = window.matchMedia("(prefers-color-scheme: dark)");
    const listener = (event: MediaQueryListEvent): void => {
      onChange(event.matches);
    };
    if (typeof query.addEventListener === "function") {
      query.addEventListener("change", listener);
      return () => query.removeEventListener("change", listener);
    }
    // Legacy WebView: addListener/removeListener pair.
    const legacy = query as unknown as {
      addListener: (listener: (event: MediaQueryListEvent) => void) => void;
      removeListener: (listener: (event: MediaQueryListEvent) => void) => void;
    };
    legacy.addListener(listener);
    return () => legacy.removeListener(listener);
  } catch {
    return () => {};
  }
}

/** Last preference applied through this module (startup or switch). */
let activePreference: ThemePreference | null = null;

/** Persist the preference (store + local cache) without applying. */
export async function saveThemePreference(next: ThemePreference): Promise<void> {
  try {
    window.localStorage.setItem(THEME_STORAGE_KEY, next);
  } catch {
    // Private storage may refuse; the store setting is the source of truth.
  }
  try {
    await setSetting(THEME_SETTING_KEY, next);
  } catch {
    // Offline from the bridge (plain `vite dev`): the cache still holds it.
  }
}

/** Restore the persisted preference at startup (store first, cache fallback). */
export async function loadThemePreference(): Promise<ThemePreference> {
  try {
    const stored = await getSetting(THEME_SETTING_KEY).catch(() => null);
    const parsed = parseThemePreference(stored);
    if (stored === "system" || stored === "light" || stored === "dark") {
      try {
        window.localStorage.setItem(THEME_STORAGE_KEY, parsed);
      } catch {
        // The store already holds it; the cache is best-effort.
      }
      return parsed;
    }
  } catch {
    // Fall through to the local cache.
  }
  try {
    const cached = window.localStorage.getItem(THEME_STORAGE_KEY);
    return parseThemePreference(cached);
  } catch {
    return "system";
  }
}

/**
 * Startup wiring for `App.svelte`: loads the preference, applies the
 * resolved scheme, and follows OS changes while the preference is
 * `system`. Returns the unsubscribe for the component teardown.
 */
export async function initTheme(): Promise<() => void> {
  let preference: ThemePreference = "system";
  try {
    preference = await loadThemePreference();
  } catch {
    preference = "system";
  }
  activePreference = preference;
  applyTheme(resolveTheme(preference, currentSystemDark()));
  return watchSystemTheme((systemDark) => {
    const current = activePreference ?? "system";
    if (current === "system") applyTheme(resolveTheme(current, systemDark));
  });
}

/**
 * Runtime switch for the Ajustes «Tema» segmented control: persists,
 * applies immediately, and updates the preference the OS watcher reads.
 */
export async function switchTheme(next: ThemePreference): Promise<ResolvedTheme> {
  await saveThemePreference(next);
  activePreference = next;
  const resolved = resolveTheme(next, currentSystemDark());
  applyTheme(resolved);
  return resolved;
}
