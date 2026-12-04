import { describe, expect, it } from "vitest";

import { consumeLanguageSavedNotice, markLanguageSavedNotice } from "./language-notice";

describe("language saved notice (one-shot across the App remount)", () => {
  it("is empty on a fresh mount", () => {
    expect(consumeLanguageSavedNotice()).toBe(false);
  });

  it("survives one remount and never reappears", () => {
    markLanguageSavedNotice();
    // The remounted SettingsScreen consumes it once and shows the banner.
    expect(consumeLanguageSavedNotice()).toBe(true);
    // Later visits see nothing: the flag is one-shot.
    expect(consumeLanguageSavedNotice()).toBe(false);
  });

  it("marking twice still shows a single banner", () => {
    markLanguageSavedNotice();
    markLanguageSavedNotice();
    expect(consumeLanguageSavedNotice()).toBe(true);
    expect(consumeLanguageSavedNotice()).toBe(false);
  });
});
