import { beforeEach, describe, expect, it, vi } from "vitest";

// The notice is module state: reset modules and re-import per test so no
// test can leak an armed flag into the next one.
beforeEach(() => {
  vi.resetModules();
});

async function freshNotice() {
  return import("./language-notice");
}

describe("language saved notice (one-shot across the App remount)", () => {
  it("is empty on a fresh mount", async () => {
    const { consumeLanguageSavedNotice } = await freshNotice();
    expect(consumeLanguageSavedNotice("es")).toBe(false);
  });

  it("shows in the new language after the remount, never again", async () => {
    const { consumeLanguageSavedNotice, markLanguageSavedNotice } = await freshNotice();
    markLanguageSavedNotice("en");
    // The remounted SettingsScreen consumes it once and shows the banner.
    expect(consumeLanguageSavedNotice("en")).toBe(true);
    // Later visits see nothing: the flag is one-shot.
    expect(consumeLanguageSavedNotice("en")).toBe(false);
  });

  it("never shows when the runtime language mismatches the target", async () => {
    const { consumeLanguageSavedNotice, markLanguageSavedNotice } = await freshNotice();
    markLanguageSavedNotice("en");
    // A failed switch leaves the runtime behind: no success banner.
    expect(consumeLanguageSavedNotice("es")).toBe(false);
    // And the mismatch still consumes the flag one-shot.
    expect(consumeLanguageSavedNotice("en")).toBe(false);
  });

  it("the last mark wins", async () => {
    const { consumeLanguageSavedNotice, markLanguageSavedNotice } = await freshNotice();
    markLanguageSavedNotice("en");
    markLanguageSavedNotice("es");
    expect(consumeLanguageSavedNotice("es")).toBe(true);
    expect(consumeLanguageSavedNotice("es")).toBe(false);
  });

  it("a disarmed notice never shows (failed switch path)", async () => {
    const { clearLanguageSavedNotice, consumeLanguageSavedNotice, markLanguageSavedNotice } =
      await freshNotice();
    markLanguageSavedNotice("en");
    clearLanguageSavedNotice();
    expect(consumeLanguageSavedNotice("en")).toBe(false);
  });
});
