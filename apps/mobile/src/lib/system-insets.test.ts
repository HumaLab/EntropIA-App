import { describe, expect, it } from "vitest";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

/**
 * I8 (e) regression: on edge-to-edge Android the system StatusBar
 * window consumes every touch in the top inset (here: 136 device px
 * = 52 CSS px). The WebView hit-test still resolves elements there,
 * but real taps never reach the app — the top strip (TopBar «Volver»,
 * ⋯, Ajustes gear) is dead until the chrome clears `--sys-top` (and
 * bottom bars clear `--sys-bottom`). MainActivity injects both vars;
 * this pins the CSS side of the contract per rule block so a restyle
 * cannot silently re-cover the chrome.
 */
const here = dirname(fileURLToPath(import.meta.url));
const appCss = readFileSync(join(here, "../app.css"), "utf8");
const fichaStyle = readFileSync(join(here, "./FichaForm.svelte"), "utf8");
const interviewStyle = readFileSync(join(here, "./ui/InterviewStyles.css"), "utf8");

function ruleBlock(source: string, selector: string): string {
  const match = source.match(new RegExp(`^\\s*${selector}\\s*\\{([^}]*)\\}`, "m"));
  if (!match) throw new Error(`no ${selector} rule found`);
  return match[1];
}

describe("system inset vars (I8 top-strip taps)", () => {
  it("the page reserves the injected top inset (covers brand bars too)", () => {
    expect(ruleBlock(appCss, "\\.page")).toContain("--sys-top");
  });

  it("the sticky top bar parks below the injected top inset", () => {
    const topbar = ruleBlock(appCss, "\\.topbar");
    expect(topbar).toContain("--sys-top");
  });

  it("fixed/sticky bottom bars clear the injected bottom inset", () => {
    expect(ruleBlock(appCss, "\\.capturebar")).toContain("--sys-bottom");
    expect(ruleBlock(appCss, "\\.thumb-zone")).toContain("--sys-bottom");
    expect(ruleBlock(appCss, "\\.snack-host")).toContain("--sys-bottom");
    expect(ruleBlock(appCss, "\\.sheet-modal")).toContain("--sys-bottom");
    expect(ruleBlock(fichaStyle, "\\.savebar")).toContain("--sys-bottom");
    expect(ruleBlock(interviewStyle, "\\.iv-actionbar")).toContain("--sys-bottom");
  });
});
