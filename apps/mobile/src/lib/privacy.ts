/**
 * T33 S7: privacy-policy link («Política de privacidad» in Ajustes).
 *
 * Google Play requires the policy link inside the app. The card shows
 * the URL as selectable text (visible even when no browser can open)
 * and opens it in the system browser through the capture plugin
 * (`open_url`, https-only). On targets without the native bridge
 * (`vite dev`/desktop) it falls back to `window.open`; when neither
 * path opens, the native failure propagates so the UI maps it through
 * `friendlyBackendError` (existing `errors.ts` pattern).
 */

import { invoke } from "@tauri-apps/api/core";

/** Published policy page (Google Play requirement, T33). */
export const PRIVACY_POLICY_URL = "https://humalab.github.io/EntropIA-App/privacidad/";

/**
 * T33 S7 https-only guard: only `https:` URLs may leave the app. The
 * native side rejects anything else; this mirrors it so `window.open`
 * never sees a non-https URL either.
 */
export function isHttpsUrl(url: string | null | undefined): boolean {
  return typeof url === "string" && url.startsWith("https://");
}

/** Opens the policy in the system browser (native) or a new tab (dev). */
export async function openPrivacyPolicy(): Promise<void> {
  if (!isHttpsUrl(PRIVACY_POLICY_URL)) throw new Error("Enlace no válido");
  try {
    await invoke("plugin:capture|open_url", { url: PRIVACY_POLICY_URL });
    return;
  } catch (nativeFailure) {
    const opener =
      typeof window !== "undefined" && typeof window.open === "function" ? window.open : null;
    if (opener) {
      // No "noopener" feature: with it, conforming browsers return null even
      // when the tab opened. Detach the opener on the returned window instead.
      const opened = opener(PRIVACY_POLICY_URL, "_blank");
      if (opened) {
        opened.opener = null;
        return;
      }
    }
    throw nativeFailure;
  }
}
