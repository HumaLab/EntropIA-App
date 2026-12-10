import { beforeEach, describe, expect, it, vi } from "vitest";

const invokeMock = vi.fn();

vi.mock("@tauri-apps/api/core", () => ({
  invoke: (...args: unknown[]) => invokeMock(...args),
}));

import {
  THEME_META_COLORS,
  THEME_SETTING_KEY,
  parseThemePreference,
  resolveTheme,
  themeMetaColor,
} from "./theme";

beforeEach(() => {
  invokeMock.mockReset();
});

describe("parseThemePreference", () => {
  it("keeps the three known preferences, defaulting to system", async () => {
    expect(parseThemePreference("system")).toBe("system");
    expect(parseThemePreference("light")).toBe("light");
    expect(parseThemePreference("dark")).toBe("dark");
    expect(parseThemePreference(null)).toBe("system");
    expect(parseThemePreference(undefined)).toBe("system");
    expect(parseThemePreference("")).toBe("system");
    expect(parseThemePreference("noche")).toBe("system");
    expect(parseThemePreference(" System ")).toBe("system");
  });
});

describe("resolveTheme", () => {
  it("explicit preferences win over the system", () => {
    expect(resolveTheme("light", true)).toBe("light");
    expect(resolveTheme("light", false)).toBe("light");
    expect(resolveTheme("dark", true)).toBe("dark");
    expect(resolveTheme("dark", false)).toBe("dark");
  });

  it("system follows the OS scheme", () => {
    expect(resolveTheme("system", true)).toBe("dark");
    expect(resolveTheme("system", false)).toBe("light");
  });
});

describe("themeMetaColor", () => {
  it("matches the theme-color the native bar reads per scheme", () => {
    expect(themeMetaColor("dark")).toBe(THEME_META_COLORS.dark);
    expect(themeMetaColor("light")).toBe(THEME_META_COLORS.light);
    expect(THEME_META_COLORS.dark).toBe("#07080c");
    expect(THEME_META_COLORS.light).toBe("#f3f4f8");
  });
});

describe("theme persistence (same settings mechanism as the language)", () => {
  it("loads the stored preference, defaulting to system when unset", async () => {
    const { loadThemePreference } = await import("./theme");
    invokeMock.mockImplementation((command: string) => {
      if (command === "store_get_setting") return Promise.resolve(null);
      return Promise.reject(new Error(`unexpected ${command}`));
    });
    await expect(loadThemePreference()).resolves.toBe("system");
  });

  it("loads a stored dark preference over the default", async () => {
    const { loadThemePreference } = await import("./theme");
    invokeMock.mockImplementation((command: string, args: { key: string }) => {
      if (command !== "store_get_setting") return Promise.reject(new Error("unexpected"));
      if (args.key === THEME_SETTING_KEY) return Promise.resolve("dark");
      return Promise.resolve(null);
    });
    await expect(loadThemePreference()).resolves.toBe("dark");
  });

  it("saves the preference under its own settings key", async () => {
    const { saveThemePreference } = await import("./theme");
    invokeMock.mockResolvedValue(undefined);
    await saveThemePreference("light");
    expect(invokeMock).toHaveBeenCalledWith("store_set_setting", {
      key: THEME_SETTING_KEY,
      value: "light",
    });
  });

  it("round-trips a save followed by a load", async () => {
    const { loadThemePreference, saveThemePreference } = await import("./theme");
    const stored = new Map<string, string>();
    invokeMock.mockImplementation((command: string, args: { key: string; value: string }) => {
      if (command === "store_set_setting") {
        stored.set(args.key, args.value);
        return Promise.resolve(undefined);
      }
      if (command === "store_get_setting") {
        return Promise.resolve(stored.get(args.key) ?? null);
      }
      return Promise.reject(new Error("unexpected"));
    });
    await saveThemePreference("dark");
    await expect(loadThemePreference()).resolves.toBe("dark");
  });
});

describe("native theme notify (T37: bars follow Ajustes without polling)", () => {
  function setWindow(value: unknown): unknown {
    const scope = globalThis as unknown as Record<string, unknown>;
    const prev = scope.window;
    scope.window = value;
    return prev;
  }

  function restoreWindow(prev: unknown): void {
    const scope = globalThis as unknown as Record<string, unknown>;
    if (prev === undefined) delete scope.window;
    else scope.window = prev;
  }

  it("notifies the Android bridge whenever a scheme is applied", async () => {
    const { applyTheme } = await import("./theme");
    const seen: string[] = [];
    const prev = setWindow({
      EntropiaTheme: { onTheme: (theme: string) => seen.push(theme) },
    });
    try {
      applyTheme("dark");
      applyTheme("light");
    } finally {
      restoreWindow(prev);
    }
    expect(seen).toEqual(["dark", "light"]);
  });

  it("applying without a bridge never throws (desktop/dev)", async () => {
    const { applyTheme } = await import("./theme");
    expect(() => applyTheme("dark")).not.toThrow();
  });
});
