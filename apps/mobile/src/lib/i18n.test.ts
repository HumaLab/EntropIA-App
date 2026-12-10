import { describe, expect, it } from "vitest";
import { en, es } from "./i18n";

function sortedKeys(table: Record<string, string>): string[] {
  return Object.keys(table).sort();
}

const esTable = es as unknown as Record<string, string>;
const enTable = en as unknown as Record<string, string>;

describe("i18n key parity", () => {
  it("es and en expose exactly the same keys", () => {
    expect(sortedKeys(enTable)).toEqual(sortedKeys(esTable));
  });

  it("every key has a non-empty translation in both tables", () => {
    for (const key of sortedKeys(esTable)) {
      expect(esTable[key].trim().length, `es.${key}`).toBeGreaterThan(0);
      expect(enTable[key].trim().length, `en.${key}`).toBeGreaterThan(0);
    }
  });

  it("covers the receipt flow and settings screens", () => {
    for (const key of [
      "confirmReceipt",
      "receiptMismatch",
      "bulkDelete",
      "deletePackage",
      "consentFormulaLabel",
      "gpsLabel",
      "languageLabel",
      "travelWarning",
    ]) {
      expect(es, key).toHaveProperty(key);
    }
  });

  it("labels the I4 item tabs, ficha groups and visor zoom", () => {
    expect(es.tabContent).toBe("Contenido");
    expect(en.tabContent).toBe("Content");
    expect(es.tabText).toBe("Texto");
    expect(en.tabText).toBe("Text");
    expect(es.fichaEssential).toBe("Esencial");
    expect(en.fichaEssential).toBe("Essential");
    expect(es.fichaMoreDetails).toBe("Más detalles");
    expect(en.fichaMoreDetails).toBe("More details");
    expect(es.zoomIn).toBe("Ampliar");
    expect(en.zoomIn).toBe("Zoom in");
    expect(es.zoomOut).toBe("Reducir");
    expect(en.zoomOut).toBe("Zoom out");
    expect(es.zoomReset).toBe("100 %");
    expect(en.zoomReset).toBe("100 %");
    expect(es.resetEditArmed).toBe("¿Seguro? Tocá de nuevo");
    expect(en.resetEditArmed).toBe("Sure? Tap again");
    expect(es.dangerZone).toBe("Zona de peligro");
    expect(en.dangerZone).toBe("Danger zone");
    expect(es.docSections).toBe("Secciones del documento");
    expect(en.docSections).toBe("Document sections");
    expect(es.photoSections).toBe("Secciones de la foto");
    expect(en.photoSections).toBe("Photo sections");
    expect(es.documentPages).toBe("Páginas del documento");
    expect(en.documentPages).toBe("Document pages");
  });

  it("labels previous/next photo and page navigation", () => {
    expect(es.prevPhoto).toBe("Foto anterior");
    expect(es.nextPhoto).toBe("Foto siguiente");
    expect(es.prevPage).toBe("Página anterior");
    expect(es.nextPage).toBe("Página siguiente");
    expect(en.prevPhoto).toBe("Previous photo");
    expect(en.nextPhoto).toBe("Next photo");
    expect(en.prevPage).toBe("Previous page");
    expect(en.nextPage).toBe("Next page");
  });

  it("labels the five crop levels from Prudente to Decidido", () => {
    expect(es.mlCropLevelLabel).toBe("Recorte automático");
    expect(en.mlCropLevelLabel).toBe("Automatic cropping");
    expect([es.mlCropLevel1Name, es.mlCropLevel5Name]).toEqual(["Prudente", "Decidido"]);
    expect([en.mlCropLevel1Name, en.mlCropLevel5Name]).toEqual(["Cautious", "Decisive"]);
    for (const level of [1, 2, 3, 4, 5] as const) {
      const name = `mlCropLevel${level}Name` as const;
      const help = `mlCropLevel${level}Help` as const;
      expect(es[name].trim().length, `es.${name}`).toBeGreaterThan(0);
      expect(en[name].trim().length, `en.${name}`).toBeGreaterThan(0);
      expect(es[help].trim().length, `es.${help}`).toBeGreaterThan(0);
      expect(en[help].trim().length, `en.${help}`).toBeGreaterThan(0);
    }
    expect(es.mlCropLevelReset).toBe("Restablecer");
    expect(en.mlCropLevelReset).toBe("Reset");
  });
});

/** T27 S7: each crop-level help states its measured cost honestly. */
describe("T27 crop-level help carries the measured costs", () => {
  it("marks level 3 as the default on 249 photos", () => {
    expect(es.mlCropLevelHelp).toContain("249");
    expect(en.mlCropLevelHelp).toContain("249");
    expect(es.mlCropLevel3Help).toContain("Predeterminado");
    expect(en.mlCropLevel3Help).toContain("Default");
  });
  it("warns that level 5 trims flush with the measured harm", () => {
    expect(es.mlCropLevel5Help).not.toContain("hacia adentro");
    expect(en.mlCropLevel5Help).not.toContain("inside");
    expect(es.mlCropLevel5Help).toContain("rescata desde 60 %");
    expect(en.mlCropLevel5Help).toContain("rescues from 60%");
    expect(es.mlCropLevel5Help).toContain("9 fotos");
    expect(en.mlCropLevel5Help).toContain("9 photos");
  });
  it("reports the level 4 cost", () => {
    expect(es.mlCropLevel4Help).toContain("7 fotos");
    expect(en.mlCropLevel4Help).toContain("7 photos");
  });
  it("reports zero over-3% loss on levels 1 and 2", () => {
    for (const level of [1, 2] as const) {
      const help = `mlCropLevel${level}Help` as const;
      expect(es[help]).toContain("ningún recorte pierde más del 3 %");
      expect(en[help]).toContain("no trim loses more than 3%");
    }
  });
});

/** T15 S7: former hard-coded Spanish labels live in i18n. */
describe("T15 S7 photo and consent strings", () => {
  it("labels the capture method and format in both languages", () => {
    expect(es.methodSystem).toBe("Cámara del sistema");
    expect(en.methodSystem).toBe("System camera");
    expect(es.methodMlkit).toBe("Escáner ML Kit");
    expect(en.methodMlkit).toBe("ML Kit scanner");
    expect(es.methodOther).toBe("Otra");
    expect(en.methodOther).toBe("Other");
    expect(es.formatOther).toBe("Otro");
    expect(en.formatOther).toBe("Other");
  });

  it("labels the GPS flag in both languages", () => {
    expect(es.gpsYes).toBe("sí");
    expect(en.gpsYes).toBe("yes");
    expect(es.gpsNo).toBe("no");
    expect(en.gpsNo).toBe("no");
  });

  it("carries the default consent formula in both languages", () => {
    expect(es.consentDefaultFormula).toContain("{entrevistado}");
    expect(en.consentDefaultFormula).toContain("{entrevistado}");
    expect(en.consentDefaultFormula).not.toBe(es.consentDefaultFormula);
  });

  it("carries the consent fallback labels in both languages", () => {
    expect(es.consentGenericInterviewee).toBe("la persona entrevistada");
    expect(en.consentGenericInterviewee.trim().length).toBeGreaterThan(0);
    expect(en.consentGenericInterviewee).not.toBe(es.consentGenericInterviewee);
    expect(es.consentGenericProject).toBe("el proyecto");
    expect(en.consentGenericProject.trim().length).toBeGreaterThan(0);
    expect(es.consentGenericToday).toBe("hoy");
    expect(en.consentGenericToday.trim().length).toBeGreaterThan(0);
  });
});

/** T15 P2: former recording-ui/photo-burst literals live in i18n. */
describe("T15 P2 recording and burst strings", () => {
  it("routes the burst save failure through i18n in both languages", () => {
    expect(es.burstSaveError).toBe("No se pudo guardar la ráfaga");
    expect(en.burstSaveError).toBe("Could not save the burst");
  });

  it("routes the slow-start note through i18n in both languages", () => {
    expect(es.slowStartNote.trim().length).toBeGreaterThan(0);
    expect(en.slowStartNote.trim().length).toBeGreaterThan(0);
    expect(en.slowStartNote).not.toBe(es.slowStartNote);
  });

  it("routes the low-space stop and warning through i18n in both languages", () => {
    expect(es.lowSpaceStopped).toBe("Se detuvo la grabación por falta de espacio");
    expect(en.lowSpaceStopped).toBe("Recording stopped: storage is almost full");
    expect(es.lowSpaceWarning).toContain("{minutes}");
    expect(en.lowSpaceWarning).toContain("{minutes}");
  });

  it("keeps the join mark a stable «corte» label in both languages", () => {
    expect(es.joinMark).toBe("corte");
    expect(en.joinMark).toBe("corte");
  });

  it("labels every recorder state in both languages", () => {
    expect([es.stateIdle, es.stateRecording, es.statePaused, es.stateError]).toEqual([
      "Detenida",
      "Grabando",
      "En pausa",
      "Error",
    ]);
    expect([en.stateIdle, en.stateRecording, en.statePaused, en.stateError]).toEqual([
      "Stopped",
      "Recording",
      "Paused",
      "Error",
    ]);
    expect(es.stateStarting.trim().length).toBeGreaterThan(0);
    expect(en.stateStarting.trim().length).toBeGreaterThan(0);
  });

  it("templates the recovered-interruption label in both languages", () => {
    expect(es.interruptedRecovered).toContain("{time}");
    expect(en.interruptedRecovered).toContain("{time}");
  });
});

/** I8 S12: interview strings merged from i18n-interview.ts (07
 * s-ent-previa/grab/pausa/det + ov-speaker). The old module and its
 * test are deleted; parity and the S15/audio-section wording live here. */
describe("I8 interview strings (ex i18n-interview)", () => {
  const keys = [
    "permissionTitle",
    "permissionBody",
    "deniedTitle",
    "deniedBody",
    "backToBatch",
    "audioBackupSection",
    "intervieweeName",
    "btActiveNotice",
    "recOnlyLocal",
    "withdrawConsent",
    "callPausedTitle",
    "callPausedBody",
    "consentInAudio",
    "audioAndTextTab",
    "fichaTab",
    "transcriptTouchHint",
    "renameSpeaker",
    "speakerField",
    "newNameField",
    "newNamePlaceholder",
    "editTranscript",
    "saveText",
    "spaceLeft",
    "tapToJump",
  ] as const;

  it("exposes every interview key in both languages, non-empty", () => {
    for (const key of keys) {
      expect(es[key].trim().length, `es.${key}`).toBeGreaterThan(0);
      expect(en[key].trim().length, `en.${key}`).toBeGreaterThan(0);
    }
  });

  it("keeps the in-audio consent hint (S15) and audio sections", () => {
    expect(es.permissionBody).toContain("marcá el consentimiento");
    expect(en.permissionBody).toContain("mark consent");
    expect(es.audioBackupSection).toBe("Entrada de audio y resguardo");
    expect(en.audioBackupSection).toBe("Audio input and backup");
    expect(es.spaceLeft).toContain("{minutes}");
    expect(en.spaceLeft).toContain("{minutes}");
    expect(es.tapToJump).toContain("{time}");
    expect(en.tapToJump).toContain("{time}");
  });
});
describe("I2 undo strings", () => {
  it("labels undo and its confirmation in both languages", () => {
    expect(es.undo).toBe("Deshacer");
    expect(en.undo).toBe("Undo");
    expect(es.undone).toBe("Se deshizo.");
    expect(en.undone).toBe("Undone.");
  });

  it("templates the deleted notice with the record name", () => {
    expect(es.deletedUndo.replace("{name}", "Acta 014")).toBe("«Acta 014» borrado.");
    expect(en.deletedUndo.replace("{name}", "Acta 014")).toBe("«Acta 014» deleted.");
  });
});

/** I2 player controls in both languages. */
describe("I2 player strings", () => {
  it("labels play, pause, restart and the ±10 s jumps", () => {
    expect([es.play, es.pause, es.fromStart]).toEqual([
      "Reproducir",
      "Pausar",
      "Desde el inicio",
    ]);
    expect([en.play, en.pause, en.fromStart]).toEqual([
      "Play",
      "Pause",
      "From the start",
    ]);
    expect(es.back10s).toBe("-10 s");
    expect(es.fwd10s).toBe("+10 s");
    expect(en.back10s).toBe("-10 s");
    expect(en.fwd10s).toBe("+10 s");
    expect(es.seekLabel).toBe("Posición de reproducción");
    expect(en.seekLabel).toBe("Playback position");
  });
});

describe("crop level overview help (T27 honesty)", () => {
  it("never claims levels 1 and 2 lose nothing", () => {
    for (const table of [es, en]) {
      expect(JSON.stringify(table)).not.toMatch(/no pierden nada|lose nothing/);
    }
  });
});

/** T29 S6/S7: the GPS help states that approximate fixes reach the EXIF too. */
describe("T29 approximate GPS in EXIF", () => {
  it("tells both languages that approximate fixes are written to the photo", () => {
    expect(es.gpsHelp).toContain("aproximada");
    expect(en.gpsHelp).toContain("approximate");
    expect(es.gpsHelp).toContain("500");
    expect(en.gpsHelp).toContain("500");
  });
});

/** T28 S6/S7: the expected receipt is never shown; the code must come from Lite/Pro. */
describe("T28 receipt safety", () => {
  it("never exposes an expected-receipt string in either language", () => {
    expect(JSON.stringify(es)).not.toContain("Acuse esperado");
    expect(JSON.stringify(en)).not.toContain("Expected receipt");
    expect(es).not.toHaveProperty("exportReceipt");
    expect(en).not.toHaveProperty("exportReceipt");
  });

  it("points the receipt prompt at Lite/Pro in both languages", () => {
    expect(es.receiptPrompt).toContain("Lite o Pro");
    expect(en.receiptPrompt).toContain("Lite or Pro");
    expect(en.receiptPrompt).not.toBe(es.receiptPrompt);
  });

  it("labels undoing the confirmation in both languages", () => {
    expect(es.unconfirmReceipt).toBe("Anular confirmación");
    expect(en.unconfirmReceipt).toBe("Undo confirmation");
    expect(es.unconfirmReceiptArmed).toContain("de nuevo");
    expect(en.unconfirmReceiptArmed).toContain("again");
  });
});

/** I3 S12: Portada, Lotes and Lote strings in both languages. */
describe("I3 cover, batches and batch strings", () => {
  it("labels the offline cover line and scan entry", () => {
    expect(es.coverSub).toBe("Archivo de campo · sin conexión");
    expect(en.coverSub).toBe("Offline field archive");
    expect(es.coverScanAction).toBe("Elegir lote y escanear documento");
    expect(en.coverScanAction).toBe("Choose a batch and scan a document");
    expect(es.coverFotoSub).toBe("Ráfaga");
    expect(en.coverFotoSub).toBe("Burst");
    expect(es.coverRecordSub).toBe("Entrevista");
    expect(en.coverRecordSub).toBe("Interview");
  });

  it("templates the offline banner with real totals", () => {
    expect(es.coverOffline).toContain("{items}");
    expect(es.coverOffline).toContain("{space}");
    expect(en.coverOffline).toContain("{items}");
    expect(en.coverOffline).toContain("{space}");
    expect(en.coverOffline).not.toBe(es.coverOffline);
  });

  it("labels the empty batches state", () => {
    expect(es.noBatchesHelp.trim().length).toBeGreaterThan(0);
    expect(en.noBatchesHelp.trim().length).toBeGreaterThan(0);
    expect(en.createFirstBatch).not.toBe(es.createFirstBatch);
  });

  it("labels the review chips and the batch export action", () => {
    expect(es.reviewed).toBe("Revisada");
    expect(en.reviewed).toBe("Reviewed");
    expect(es.unreviewed).toBe("Sin revisar");
    expect(en.unreviewed).toBe("Not reviewed");
    expect(es.exportBatch).toBe("Exportar este lote");
    expect(en.exportBatch).toBe("Export this batch");
  });
});
