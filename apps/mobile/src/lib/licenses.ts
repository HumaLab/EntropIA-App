/**
 * Third-party code notices shown in Settings (T8 S6a fix A4, offline).
 *
 * The Apache-2.0 text is bundled as a static asset (`?raw`, compiled into
 * the JS) so the section works with no network — mirroring
 * `THIRD_PARTY_NOTICES.md`, which stays the authoritative record.
 */

import apacheText from "../assets/licenses/apache-2.0.txt?raw";

export const APACHE_2_0_TEXT: string = apacheText;

export interface ThirdPartyLicense {
  /** Stable id for tests and anchors. */
  id: string;
  /** Upstream project name. */
  project: string;
  /** Upstream repository URL. */
  repository: string;
  /** Pinned upstream commit. */
  commit: string;
  /** SPDX license id. */
  license: string;
  /** Short human-readable notice (paths, grant, NOTICE check). */
  notice: string;
}

export const THIRD_PARTY_LICENSES: ThirdPartyLicense[] = [
  {
    id: "makeacopy-raster",
    project: "MakeACopy",
    repository: "https://github.com/egdels/makeacopy",
    commit: "a72a7cfd9edeec888f6d02efad4f74790fc80777",
    license: "Apache-2.0",
    notice:
      "Document raster (Gray, LazyGradients, Enhance, BlackWhite) copied " +
      "2026-11-24 into the capture plugin " +
      "(plugins/tauri-plugin-capture/android/.../capture/raster/, package " +
      "renamed, modification noted per Apache-2.0 §4(b)). The Enhance code " +
      "is ported from Sheet by the same sole author and contributed to " +
      "MakeACopy by its author under Apache-2.0 (see THIRD_PARTY_NOTICES.md " +
      "for the full license chain). The upstream NOTICE was checked: none " +
      "of its items applies to these files.",
  },
];
