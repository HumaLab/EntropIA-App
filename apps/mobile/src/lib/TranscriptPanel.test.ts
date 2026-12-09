import { describe, expect, it } from "vitest";

// RED T6 S6: TranscriptPanel states through the logic the panel owns.
// The panel itself is a `.svelte` view (node env has no DOM: the
// project tests component decisions through pure helpers, like
// `item-delete.test.ts`); every state below feeds one visible panel
// branch: idle, running, error models_missing, done with/without
// speakers, confirm replace.
import { es, en } from "./i18n";
import { parseTranscriptionError, TRANSCRIPTION_ERROR_KEYS } from "./transcription";
import {
  needsReplaceConfirm,
  resolveTranscriptMode,
  transcribeHint,
  transcriptionErrorMessage,
  transcriptionPhaseLabel,
  transcriptPlainText,
  transcriptViewerRows,
} from "./transcript-view";

const SAVED_DIARIZED = {
  itemId: "it-1",
  segments: [
    { startMs: 500, endMs: 2000, text: "hola", speaker: "1" },
    { startMs: 2000, endMs: 3500, text: "mundo", speaker: "2" },
  ],
  models: [
    {
      modelId: "asr-moonshine-tiny-es",
      modelVersion: "8779ea4",
      modelSha256: "aa+bb",
    },
  ],
  diarized: true,
  createdAt: "t",
  updatedAt: "t",
};

const SAVED_PLAIN = { ...SAVED_DIARIZED, segments: SAVED_DIARIZED.segments.map((s) => ({ ...s, speaker: null })), diarized: false };

describe("TranscriptPanel idle state", () => {
  it("offers Transcribir with the unchecked Separate-speakers box", () => {
    expect(es.transcribe).toBe("Transcribir");
    expect(en.transcribe).toBe("Transcribe");
    expect(es.separateSpeakers).toBe("Separar hablantes");
    expect(en.separateSpeakers).toBe("Separate speakers");
  });

  it("hints the S22 cost for both checkbox states", () => {
    for (const lang of ["es", "en"] as const) {
      expect(transcribeHint(false, lang)).toContain("S22");
      expect(transcribeHint(true, lang)).toContain("S22");
      expect(transcribeHint(true, lang)).not.toBe(transcribeHint(false, lang));
    }
    expect(transcribeHint(false, "es")).toContain("2 min");
    expect(transcribeHint(true, "es")).toContain("30 min");
  });

  it("resolves idle with nothing saved and no job", () => {
    expect(resolveTranscriptMode(null, null)).toBe("idle");
    expect(resolveTranscriptMode(null, { state: "idle" })).toBe("idle");
  });
});

describe("TranscriptPanel running state", () => {
  it("reattaches to the running job on re-entry", () => {
    expect(resolveTranscriptMode(SAVED_DIARIZED, { state: "running" })).toBe(
      "running",
    );
  });

  it("labels every native phase in both languages", () => {
    for (const phase of ["decoding", "transcribing", "diarizing"] as const) {
      expect(transcriptionPhaseLabel(phase, "es").trim().length).toBeGreaterThan(0);
      expect(transcriptionPhaseLabel(phase, "en").trim().length).toBeGreaterThan(0);
      expect(transcriptionPhaseLabel(phase, "en")).not.toBe(
        transcriptionPhaseLabel(phase, "es"),
      );
    }
  });

  it("offers Cancelar while running", () => {
    expect(es.cancel).toBe("Cancelar");
    expect(en.cancel).toBe("Cancel");
  });
});

describe("TranscriptPanel error models_missing state", () => {
  it("maps the stable code through the transcription error keys", () => {
    expect(TRANSCRIPTION_ERROR_KEYS.models_missing).toBe(
      "transcriptionErrorModelsMissing",
    );
    expect(es).toHaveProperty("transcriptionErrorModelsMissing");
    expect(en).toHaveProperty("transcriptionErrorModelsMissing");
  });

  it("lists the missing models and points at Modelos", () => {
    const parsed = parseTranscriptionError(
      "models_missing:vad-silero-v5,diar-pyannote-seg-3",
    );
    expect(parsed.code).toBe("models_missing");
    const message = transcriptionErrorMessage(parsed.code, parsed.missingModelIds, "es");
    expect(message).toContain("vad-silero-v5");
    expect(message).toContain("diar-pyannote-seg-3");
    expect(es.modelsManage.trim().length).toBeGreaterThan(0);
  });

  it("keeps busy as already-running and cancelled quiet", () => {
    expect(
      transcriptionErrorMessage(parseTranscriptionError("busy").code, [], "es"),
    ).toBe("Ya hay una transcripción en curso");
    expect(
      transcriptionErrorMessage(parseTranscriptionError("cancelled").code, [], "es"),
    ).toBe("Transcripción cancelada");
  });
});

describe("TranscriptPanel done state", () => {
  it("shows every segment in order with speakers when diarized", () => {
    expect(resolveTranscriptMode(SAVED_DIARIZED, { state: "idle" })).toBe("done");
    const rows = transcriptViewerRows(SAVED_DIARIZED.segments, true, "es");
    expect(rows).toHaveLength(2);
    expect(rows[0]).toEqual({ time: "00:00", speaker: "Hablante 1", text: "hola" });
    expect(rows[1]).toEqual({ time: "00:02", speaker: "Hablante 2", text: "mundo" });
    expect(transcriptViewerRows(SAVED_DIARIZED.segments, true, "en")[0].speaker).toBe(
      "Speaker 1",
    );
  });

  it("omits the speaker without diarization", () => {
    expect(resolveTranscriptMode(SAVED_PLAIN, null)).toBe("done");
    const rows = transcriptViewerRows(SAVED_PLAIN.segments, false, "es");
    expect(rows[0]).toEqual({ time: "00:00", speaker: null, text: "hola" });
    expect(transcriptPlainText(SAVED_PLAIN.segments, false, "es")).toBe(
      "[00:00:00] hola\n[00:00:02] mundo",
    );
  });

  it("copies the same line format as the PC export", () => {
    expect(transcriptPlainText(SAVED_DIARIZED.segments, true, "es")).toBe(
      "[00:00:00] Hablante 1: hola\n[00:00:02] Hablante 2: mundo",
    );
    expect(es.transcriptCopy).toBe("Copiar texto");
    expect(en.transcriptCopy).toBe("Copy text");
  });
});

describe("TranscriptPanel confirm replace state", () => {
  it("asks before replacing a saved transcript only", () => {
    expect(needsReplaceConfirm(SAVED_DIARIZED)).toBe(true);
    expect(needsReplaceConfirm(null)).toBe(false);
  });

  it("labels replace and delete with two-tap confirmations", () => {
    expect(es.transcribeAgain).toBe("Volver a transcribir");
    expect(en.transcribeAgain).toBe("Transcribe again");
    expect(es.transcriptReplaceArmed).toContain("de nuevo");
    expect(en.transcriptReplaceArmed).toContain("again");
    expect(es.transcriptDelete).toBe("Borrar transcripción");
    expect(en.transcriptDelete).toBe("Delete transcript");
    expect(es.transcriptDeleteArmed).toContain("de nuevo");
    expect(en.transcriptDeleteArmed).toContain("again");
  });
});
