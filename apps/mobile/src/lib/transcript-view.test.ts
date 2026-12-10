import { describe, expect, it } from "vitest";

// RED T6 S6: pure transcript view helpers (viewer time labels, PC-export
// plain-text lines, active segment, error strings, panel mode).
import {
  applyTranscriptEdit,
  cleanTranscriptText,
  formatTranscriptTime,
  formatTranscriptTimestamp,
  needsReplaceConfirm,
  renameTranscriptSpeaker,
  resolveTranscriptMode,
  segmentAtTime,
  speakerLabel,
  transcriptionErrorMessage,
  transcriptExportLine,
  transcriptPlainText,
  transcriptSpeakerIds,
} from "./transcript-view";

describe("formatTranscriptTime (viewer label)", () => {
  it("shows mm:ss below the hour", () => {
    expect(formatTranscriptTime(0)).toBe("00:00");
    expect(formatTranscriptTime(12_000)).toBe("00:12");
    expect(formatTranscriptTime(65_000)).toBe("01:05");
  });

  it("shows h:mm:ss past the hour", () => {
    expect(formatTranscriptTime(3_661_000)).toBe("1:01:01");
    expect(formatTranscriptTime(3_599_999)).toBe("59:59");
  });

  it("clamps negative input", () => {
    expect(formatTranscriptTime(-500)).toBe("00:00");
  });
});

describe("formatTranscriptTimestamp (PC export parity)", () => {
  it("always renders hh:mm:ss like the Rust transcript_time", () => {
    expect(formatTranscriptTimestamp(0)).toBe("00:00:00");
    expect(formatTranscriptTimestamp(12_000)).toBe("00:00:12");
    expect(formatTranscriptTimestamp(3_661_000)).toBe("01:01:01");
  });
});

describe("cleanTranscriptText (PC export parity)", () => {
  it("collapses newlines and tabs to single spaces like the Rust cleaner", () => {
    expect(cleanTranscriptText("hola\nmundo")).toBe("hola mundo");
    expect(cleanTranscriptText("a\r\n\tb")).toBe("a b");
    expect(cleanTranscriptText("  ya  ")).toBe("  ya  ");
  });
});

describe("transcriptExportLine (same line format as the PC export)", () => {
  it("renders the diarized line with the speaker", () => {
    expect(
      transcriptExportLine(
        { startMs: 12_000, endMs: 15_000, text: "hola", speaker: "1" },
        true,
        "es",
      ),
    ).toBe("[00:00:12] Hablante 1: hola");
    expect(
      transcriptExportLine(
        { startMs: 12_000, endMs: 15_000, text: "hola", speaker: "1" },
        true,
        "en",
      ),
    ).toBe("[00:00:12] Speaker 1: hola");
  });

  it("omits the speaker part without diarization", () => {
    expect(
      transcriptExportLine(
        { startMs: 0, endMs: 1000, text: "solo", speaker: null },
        false,
        "es",
      ),
    ).toBe("[00:00:00] solo");
  });

  it("omits the speaker part when a diarized segment carries none", () => {
    expect(
      transcriptExportLine(
        { startMs: 0, endMs: 1000, text: "solo", speaker: null },
        true,
        "es",
      ),
    ).toBe("[00:00:00] solo");
  });

  it("cleans line breaks before rendering", () => {
    expect(
      transcriptExportLine(
        { startMs: 0, endMs: 1000, text: "ho\nla", speaker: null },
        false,
        "es",
      ),
    ).toBe("[00:00:00] ho la");
  });
});

describe("transcriptPlainText", () => {
  it("joins one line per segment in order", () => {
    expect(
      transcriptPlainText(
        [
          { startMs: 0, endMs: 1000, text: "a", speaker: null },
          { startMs: 1000, endMs: 2000, text: "b", speaker: null },
        ],
        false,
        "es",
      ),
    ).toBe("[00:00:00] a\n[00:00:01] b");
  });
});

describe("segmentAtTime", () => {
  const segments = [
    { startMs: 0, endMs: 1000, text: "a", speaker: null },
    { startMs: 1000, endMs: 2000, text: "b", speaker: null },
  ];

  it("returns the segment holding the time", () => {
    expect(segmentAtTime(segments, 0)).toBe(0);
    expect(segmentAtTime(segments, 999)).toBe(0);
    expect(segmentAtTime(segments, 1000)).toBe(1);
  });

  it("returns -1 outside every segment", () => {
    expect(segmentAtTime(segments, 2000)).toBe(-1);
    expect(segmentAtTime([], 500)).toBe(-1);
  });
});

describe("speakerLabel", () => {
  it("labels the speaker in both languages", () => {
    expect(speakerLabel("1", "es")).toBe("Hablante 1");
    expect(speakerLabel("1", "en")).toBe("Speaker 1");
  });
});

describe("transcriptionErrorMessage", () => {
  it("shows the busy notice", () => {
    expect(transcriptionErrorMessage("busy", [], "es")).toBe(
      "Ya hay una transcripción en curso",
    );
    expect(transcriptionErrorMessage("busy", [], "en")).toBe(
      "A transcription is already running",
    );
  });

  it("lists the missing models for models_missing", () => {
    const es = transcriptionErrorMessage(
      "models_missing",
      ["vad-silero-v5", "diar-pyannote-seg-3"],
      "es",
    );
    expect(es).toContain("vad-silero-v5");
    expect(es).toContain("diar-pyannote-seg-3");
    expect(es).toContain("Modelos");
    const en = transcriptionErrorMessage("models_missing", ["vad-silero-v5"], "en");
    expect(en).toContain("vad-silero-v5");
    expect(en).toContain("Models");
  });

  it("keeps cancelled a quiet notice", () => {
    expect(transcriptionErrorMessage("cancelled", [], "es")).toBe(
      "Transcripción cancelada",
    );
    expect(transcriptionErrorMessage("cancelled", [], "en")).toBe(
      "Transcription cancelled",
    );
  });

  it("covers the remaining codes in both languages", () => {
    for (const code of ["audio_unreadable", "out_of_memory", "internal"] as const) {
      for (const lang of ["es", "en"] as const) {
        expect(
          transcriptionErrorMessage(code, [], lang).trim().length,
          `${code}.${lang}`,
        ).toBeGreaterThan(0);
      }
    }
    expect(transcriptionErrorMessage("internal", [], "en")).not.toBe(
      transcriptionErrorMessage("internal", [], "es"),
    );
  });
});

describe("resolveTranscriptMode", () => {
  const saved = {
    itemId: "it-1",
    segments: [],
    models: [],
    diarized: false,
    createdAt: "t",
    updatedAt: "t",
  };

  it("prefers the running job over any saved row (reattach)", () => {
    expect(resolveTranscriptMode(saved, { state: "running" })).toBe("running");
    expect(resolveTranscriptMode(null, { state: "running" })).toBe("running");
  });

  it("shows done when a transcript is saved and no job runs", () => {
    expect(resolveTranscriptMode(saved, { state: "idle" })).toBe("done");
    expect(resolveTranscriptMode(saved, null)).toBe("done");
  });

  it("stays idle with nothing saved and no job", () => {
    expect(resolveTranscriptMode(null, { state: "idle" })).toBe("idle");
    expect(resolveTranscriptMode(null, null)).toBe("idle");
  });

  it("surfaces the terminal job states", () => {
    expect(resolveTranscriptMode(saved, { state: "done" })).toBe("done");
    expect(
      resolveTranscriptMode(null, { state: "error", error: "internal" }),
    ).toBe("error");
  });
});

describe("needsReplaceConfirm", () => {
  it("asks before replacing a saved transcript only", () => {
    expect(
      needsReplaceConfirm({
        itemId: "it-1",
        segments: [],
        models: [],
        diarized: false,
        createdAt: "t",
        updatedAt: "t",
      }),
    ).toBe(true);
    expect(needsReplaceConfirm(null)).toBe(false);
  });
});

describe("transcriptSpeakerIds (I5 rename sheet)", () => {
  it("lists unique non-null speakers in first-seen order", () => {
    expect(
      transcriptSpeakerIds([
        { startMs: 0, endMs: 1000, text: "a", speaker: "1" },
        { startMs: 1000, endMs: 2000, text: "b", speaker: "2" },
        { startMs: 2000, endMs: 3000, text: "c", speaker: "1" },
        { startMs: 3000, endMs: 4000, text: "d", speaker: null },
      ]),
    ).toEqual(["1", "2"]);
    expect(transcriptSpeakerIds([])).toEqual([]);
  });
});

describe("renameTranscriptSpeaker (I5 BottomSheet)", () => {
  const segments = [
    { startMs: 0, endMs: 1000, text: "a", speaker: "1" },
    { startMs: 1000, endMs: 2000, text: "b", speaker: "2" },
  ];

  it("renames every segment of the chosen speaker", () => {
    expect(renameTranscriptSpeaker(segments, "1", "Marta")).toEqual([
      { startMs: 0, endMs: 1000, text: "a", speaker: "Marta" },
      { startMs: 1000, endMs: 2000, text: "b", speaker: "2" },
    ]);
  });

  it("ignores a blank name or an unknown speaker", () => {
    expect(renameTranscriptSpeaker(segments, "1", "  ")).toEqual(segments);
    expect(renameTranscriptSpeaker(segments, "9", "Marta")).toEqual(segments);
  });
});

describe("applyTranscriptEdit (I5 editor)", () => {
  const segments = [
    { startMs: 0, endMs: 1000, text: "a", speaker: "1" },
    { startMs: 1000, endMs: 2000, text: "b", speaker: null },
  ];

  it("replaces segment texts keeping times and speakers", () => {
    expect(applyTranscriptEdit(segments, ["hola", "mundo"])).toEqual([
      { startMs: 0, endMs: 1000, text: "hola", speaker: "1" },
      { startMs: 1000, endMs: 2000, text: "mundo", speaker: null },
    ]);
  });

  it("keeps the original when there is nothing to apply", () => {
    expect(applyTranscriptEdit(segments, [])).toEqual(segments);
    expect(applyTranscriptEdit(segments, ["  "])).toEqual(segments);
  });
});
