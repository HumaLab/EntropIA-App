/**
 * T33 S7: privacy-policy link (Ajustes → «Política de privacidad»).
 *
 * The URL is a single constant shared by the card and the opener; only
 * `https:` URLs may leave the app (the native side rejects anything
 * else, and the TS guard mirrors it so `window.open` never sees a
 * non-https URL either).
 */

import { beforeEach, describe, expect, it, vi } from "vitest";

const invokeMock = vi.fn();

vi.mock("@tauri-apps/api/core", () => ({
  invoke: (...args: unknown[]) => invokeMock(...args),
}));

import { PRIVACY_POLICY_URL, isHttpsUrl, openPrivacyPolicy } from "./privacy";

beforeEach(() => {
  invokeMock.mockReset();
  delete (globalThis as Record<string, unknown>).window;
});

describe("privacy policy link (T33 S7)", () => {
  it("points at the published policy page", () => {
    expect(PRIVACY_POLICY_URL).toBe("https://humalab.github.io/EntropIA-App/privacidad/");
  });

  it("accepts only https URLs", () => {
    expect(isHttpsUrl(PRIVACY_POLICY_URL)).toBe(true);
    expect(isHttpsUrl("https://example.com/x")).toBe(true);
    expect(isHttpsUrl("http://humalab.github.io/EntropIA-App/privacidad/")).toBe(false);
    expect(isHttpsUrl("ftp://example.com/x")).toBe(false);
    expect(isHttpsUrl("javascript:alert(1)")).toBe(false);
    expect(isHttpsUrl("")).toBe(false);
    expect(isHttpsUrl(null)).toBe(false);
    expect(isHttpsUrl(undefined)).toBe(false);
  });

  it("opens the policy through the capture plugin", async () => {
    invokeMock.mockResolvedValue(undefined);
    await openPrivacyPolicy();
    expect(invokeMock).toHaveBeenCalledWith("plugin:capture|open_url", {
      url: PRIVACY_POLICY_URL,
    });
  });

  it("falls back to window.open when the native bridge is missing (vite dev)", async () => {
    invokeMock.mockRejectedValue(new Error("unsupported on this platform"));
    const tab: { closed: boolean; opener: unknown } = { closed: false, opener: {} };
    const openMock = vi.fn().mockReturnValue(tab);
    (globalThis as Record<string, unknown>).window = { open: openMock };
    await openPrivacyPolicy();
    expect(openMock).toHaveBeenCalledWith(PRIVACY_POLICY_URL, "_blank");
    expect(tab.opener).toBeNull();
  });

  it("rethrows the native failure when no browser can open (both paths dead)", async () => {
    const failure = new Error("No se pudo abrir el enlace");
    invokeMock.mockRejectedValue(failure);
    (globalThis as Record<string, unknown>).window = { open: vi.fn().mockReturnValue(null) };
    await expect(openPrivacyPolicy()).rejects.toBe(failure);
  });

  it("rethrows without window (no fallback available)", async () => {
    const failure = new Error("No se pudo abrir el enlace");
    invokeMock.mockRejectedValue(failure);
    await expect(openPrivacyPolicy()).rejects.toBe(failure);
  });
});
