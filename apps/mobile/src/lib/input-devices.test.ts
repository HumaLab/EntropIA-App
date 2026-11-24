import { describe, expect, it } from "vitest";
import {
  INPUT_DEVICE_SETTING_KEY,
  inputChangedMessage,
  inputFallbackMessage,
  resolveSelectedInput,
  shouldShowInputSelector,
  type InputDeviceOption,
} from "./recording-ui";

const builtin: InputDeviceOption = { id: "1", type: "builtin", name: "Built-in" };
const wired: InputDeviceOption = { id: "5", type: "wired", name: "Wired" };

describe("input selector visibility (T7 S5c)", () => {
  it("hides with a single builtin input, shows with an external mic", () => {
    expect(shouldShowInputSelector([builtin])).toBe(false);
    expect(shouldShowInputSelector([builtin, wired])).toBe(true);
    expect(shouldShowInputSelector([])).toBe(false);
  });

  it("preselects builtin and restores the remembered choice", () => {
    expect(resolveSelectedInput([builtin, wired], null)).toBeNull();
    expect(resolveSelectedInput([builtin, wired], "")).toBeNull();
    expect(resolveSelectedInput([builtin, wired], "5")).toBe("5");
    // A gone device falls back to builtin (no stale pick).
    expect(resolveSelectedInput([builtin, wired], "999")).toBeNull();
    expect(resolveSelectedInput([builtin], "5")).toBeNull();
  });

  it("remembers the choice in the interview mic setting key", () => {
    expect(INPUT_DEVICE_SETTING_KEY).toBe("interview.micDeviceId");
  });
});

describe("input banners (T7 S5c)", () => {
  it("explains the fallback and the disconnect in both languages", () => {
    expect(inputFallbackMessage("es")).toContain("No se pudo usar el micrófono elegido");
    expect(inputFallbackMessage("en")).toContain("Couldn");
    expect(inputChangedMessage("es")).toContain("Se desconectó el micrófono externo");
    expect(inputChangedMessage("en")).toContain("disconnected");
  });
});

describe("stale and single inputs (T7 S5c fixes)", () => {
  it("resolveSelectedInput(stale id) is null", () => {
    expect(resolveSelectedInput([builtin, wired], "stale-id")).toBeNull();
    expect(resolveSelectedInput([builtin, wired], "  ")).toBeNull();
  });

  it("shouldShowInputSelector(single) is false", () => {
    expect(shouldShowInputSelector([builtin])).toBe(false);
    expect(shouldShowInputSelector([])).toBe(false);
    expect(shouldShowInputSelector([wired])).toBe(false);
  });
});

describe("no selection changes nothing (T7 S5c)", () => {
  it("builtin keeps the default mic path", () => {
    // Null/builtin means the plugin never calls setPreferredDevice.
    expect(resolveSelectedInput([builtin], null)).toBeNull();
    expect(resolveSelectedInput([builtin, wired], null)).toBeNull();
  });
});
