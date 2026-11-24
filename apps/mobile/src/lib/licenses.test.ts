import { describe, expect, it } from "vitest";

import { THIRD_PARTY_LICENSES } from "./licenses";

describe("third-party licenses entry (T8 S6a fix A4)", () => {
  it("lists the MakeACopy raster with repo, commit and license", () => {
    const entry = THIRD_PARTY_LICENSES.find((item) => item.id === "makeacopy-raster");
    expect(entry).toBeDefined();
    expect(entry!.project).toMatch(/MakeACopy/);
    expect(entry!.repository).toBe("https://github.com/egdels/makeacopy");
    expect(entry!.commit).toBe("a72a7cfd9edeec888f6d02efad4f74790fc80777");
    expect(entry!.license).toBe("Apache-2.0");
    expect(entry!.notice.length).toBeGreaterThan(0);
  });

  it("bundles the full Apache-2.0 text offline", async () => {
    const { APACHE_2_0_TEXT } = await import("./licenses");
    expect(APACHE_2_0_TEXT).toMatch(/Apache License/);
    expect(APACHE_2_0_TEXT).toMatch(/Version 2\.0, January 2004/);
    expect(APACHE_2_0_TEXT).toMatch(/END OF TERMS AND CONDITIONS/);
  });
});
