import { describe, expect, it } from "vitest";
import { getLang, setLang } from "./i18n";
import {
  currentInterviewStrings,
  interviewEn,
  interviewEs,
  interviewStrings,
} from "./i18n-interview";

function sortedKeys(table: Record<string, string>): string[] {
  return Object.keys(table).sort();
}

const esTable = interviewEs as unknown as Record<string, string>;
const enTable = interviewEn as unknown as Record<string, string>;

describe("i18n-interview key parity (I5)", () => {
  it("es and en expose exactly the same keys", () => {
    expect(sortedKeys(enTable)).toEqual(sortedKeys(esTable));
  });

  it("every key has a non-empty translation in both tables", () => {
    for (const key of sortedKeys(esTable)) {
      expect(esTable[key].trim().length, `es.${key}`).toBeGreaterThan(0);
      expect(enTable[key].trim().length, `en.${key}`).toBeGreaterThan(0);
    }
  });

  it("keeps the in-audio consent hint (S15) and audio sections", () => {
    expect(interviewEs.permissionBody).toContain("marcá el consentimiento");
    expect(interviewEn.permissionBody).toContain("mark consent");
    expect(interviewEs.audioBackupSection).toBe("Entrada de audio y resguardo");
    expect(interviewEn.audioBackupSection).toBe("Audio input and backup");
    expect(interviewEs.spaceLeft).toContain("{minutes}");
    expect(interviewEn.spaceLeft).toContain("{minutes}");
    expect(interviewEs.tapToJump).toContain("{time}");
    expect(interviewEn.tapToJump).toContain("{time}");
  });

  it("reads through the app language", () => {
    const prev = getLang();
    try {
      setLang("es");
      expect(interviewStrings().renameSpeaker).toBe("Renombrar hablante");
      expect(currentInterviewStrings().renameSpeaker).toBe("Renombrar hablante");
      setLang("en");
      expect(interviewStrings().renameSpeaker).toBe("Rename speaker");
      expect(currentInterviewStrings().renameSpeaker).toBe("Rename speaker");
      expect(interviewStrings("es").withdrawConsent).toBe("Retirar consentimiento");
    } finally {
      setLang(prev);
    }
  });
});
