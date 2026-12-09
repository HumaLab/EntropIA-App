/**
 * Typed wrappers over the store Tauri commands (T1, T2). One function per
 * command, typed results; invoke arg names match the Rust parameter names
 * (snake_case). Screens call these instead of raw `invoke`.
 */

import { invoke } from "@tauri-apps/api/core";

export interface Batch {
  id: string;
  name: string;
  createdAt: string;
  renamedAt: string | null;
}

export interface BatchSummary {
  id: string;
  name: string;
  createdAt: string;
  renamedAt: string | null;
  itemCount: number;
  spaceBytes: number;
}

export interface ItemSummary {
  id: string;
  batchId: string;
  itemType: string;
  revision: number;
  capturedAt: string;
  title: string;
  consentStatus: string | null;
  filesBytes: number;
  exportable: boolean;
}

export interface FileRow {
  id: string;
  pageId: string | null;
  role: string;
  relPath: string;
  sha256: string;
  bytes: number;
  durationMs: number | null;
  createdAt: string;
  /**
   * Edited-output filter (T8 S6a): `original` unless the page edit chose
   * `enhanced` or `bw`. Older rows read `original` via the DB default.
   */
  filter: string;
}

export interface PageDetail {
  pageId: string;
  position: number;
  createdAt: string;
  files: FileRow[];
}

export interface ConsentState {
  status: string;
  startMs: number;
  endMs: number | null;
  markedLater: boolean;
  markedBy: string | null;
  markedAt: string | null;
  formula: string;
  formulaVersion: number;
  allowTranscriptionService: boolean;
  allowCloudStorage: boolean;
}

export interface Marker {
  id: number;
  ms: number;
  text: string;
}

export interface ItemDetail {
  id: string;
  batchId: string;
  itemType: string;
  revision: number;
  capturedAt: string;
  metadata: unknown;
  participants: unknown;
  /** Capture-sourced fields still pending review (R6 S6c). */
  provisionalFields: string[];
  deleted: boolean;
  pages: PageDetail[];
  files: FileRow[];
  consent: ConsentState | null;
  markers: Marker[];
  exportable: boolean;
}

export interface ExportItem {
  itemId: string;
  revision: number;
}

export interface ExportRecord {
  id: string;
  createdAt: string;
  zipRelPath: string;
  fingerprint: string;
  expectedReceipt: string;
  confirmedAt: string | null;
  items: ExportItem[];
}

export interface BulkCandidate {
  itemId: string;
  revision: number;
}

export interface ExportPackageItem {
  itemId: string;
  revision: number;
}

export interface ExportPackage {
  id: string;
  createdAt: string;
  zipRelPath: string;
  fingerprint: string;
  expectedReceipt: string;
  confirmedAt: string | null;
  sizeBytes: number;
  itemCount: number;
  items: ExportPackageItem[];
}

export interface ConsentFormula {
  formula: string;
  formulaVersion: number;
}

export interface ConsentUpdate {
  status?: string;
  startMs?: number;
  endMs?: number;
  clearEndMs?: boolean;
  markedLater?: boolean;
  markedBy?: string;
  formula?: string;
  formulaVersion?: number;
  allowTranscriptionService?: boolean;
  allowCloudStorage?: boolean;
  recoveredDurationMs?: number;
  listenedFully?: boolean;
}

export function createBatch(name: string): Promise<Batch> {
  return invoke<Batch>("store_create_batch", { name });
}

export function renameBatch(id: string, name: string): Promise<Batch> {
  return invoke<Batch>("store_rename_batch", { id, name });
}

export function listBatches(): Promise<BatchSummary[]> {
  return invoke<BatchSummary[]>("store_list_batches");
}

export function deleteBatch(id: string): Promise<void> {
  return invoke<void>("store_delete_batch", { id });
}

export function createItem(
  batchId: string,
  itemType: "document" | "photo" | "interview",
  capturedAt: string,
  metadataJson: string,
  participantsJson?: string,
  /** R6 S6c capture-sourced fields pending review (document/photo only). */
  provisionalFields?: string[],
): Promise<ItemDetail> {
  return invoke<ItemDetail>("store_create_item", {
    batch_id: batchId,
    item_type: itemType,
    captured_at: capturedAt,
    metadata_json: metadataJson,
    participants_json: participantsJson ?? null,
    provisional_json: provisionalFields ? JSON.stringify(provisionalFields) : null,
  });
}

export function getItem(id: string): Promise<ItemDetail> {
  return invoke<ItemDetail>("store_get_item", { id });
}

export function listItems(batchId: string): Promise<ItemSummary[]> {
  return invoke<ItemSummary[]>("store_list_items", { batch_id: batchId });
}

export function updateFicha(
  itemId: string,
  metadataJson?: string,
  participantsJson?: string,
  /** R6 S6c fields the user confirmed (edited or via «Confirmar»). */
  clearProvisional?: string[],
): Promise<ItemDetail> {
  return invoke<ItemDetail>("store_update_ficha", {
    item_id: itemId,
    metadata_json: metadataJson ?? null,
    participants_json: participantsJson ?? null,
    clear_provisional_json: clearProvisional ? JSON.stringify(clearProvisional) : null,
  });
}

export function deleteItem(itemId: string): Promise<void> {
  return invoke<void>("store_delete_item", { item_id: itemId });
}

/**
 * T32 S6 outcome of the shared-audio repair: `detached` tells whether
 * this item lost the row it did not start, `sharedWith` lists the other
 * items referencing the same bytes, `keptBy` names the proven owner.
 */
export interface AudioRepairReport {
  detached: boolean;
  sharedWith: string[];
  keptBy: string | null;
}

/**
 * T32 S6 conservative repair for an interview holding another interview's
 * audio: only the proven non-starter loses its file row, bytes on disk
 * are never touched. Ambiguous shares are left in place and reported.
 */
export function repairInterviewAudio(itemId: string): Promise<AudioRepairReport> {
  return invoke<AudioRepairReport>("store_repair_interview_audio", {
    item_id: itemId,
  });
}

/**
 * R10 S10 «Mover a otro lote»: reassigns the item, keeping its pages and
 * file rows untouched (paths are files-dir-relative, never batch-scoped)
 * and its export history keyed by item id. Bumps the revision.
 */
export function moveItem(itemId: string, targetBatchId: string): Promise<ItemDetail> {
  return invoke<ItemDetail>("store_move_item", {
    item_id: itemId,
    target_batch_id: targetBatchId,
  });
}

export function addPage(itemId: string, originalSrcPath: string): Promise<PageDetail> {
  return invoke<PageDetail>("store_add_page", {
    item_id: itemId,
    original_src_path: originalSrcPath,
  });
}

export function addEdited(
  pageId: string,
  editedSrcPath: string,
  filter?: "original" | "enhanced" | "bw",
): Promise<FileRow> {
  return invoke<FileRow>("store_add_edited", {
    page_id: pageId,
    edited_src_path: editedSrcPath,
    filter: filter ?? null,
  });
}

export function reorderPages(
  itemId: string,
  orderedPageIds: string[],
): Promise<PageDetail[]> {
  return invoke<PageDetail[]>("store_reorder_pages", {
    item_id: itemId,
    ordered_page_ids: orderedPageIds,
  });
}

export function deletePage(pageId: string): Promise<void> {
  return invoke<void>("store_delete_page", { page_id: pageId });
}

/**
 * R7a S7 phone-local edit params (rotation/straighten/crop/quad/filter)
 * for one page (documents) or one photo item. Restores the editor state
 * on reopen; never enters the export manifest, never bumps the revision.
 */
export function setEditState(targetId: string, editJson: string): Promise<void> {
  return invoke<void>("store_set_edit_state", {
    target_id: targetId,
    edit_json: editJson,
  });
}

export function getEditState(targetId: string): Promise<string | null> {
  return invoke<string | null>("store_get_edit_state", {
    target_id: targetId,
  });
}

export function clearEditState(targetId: string): Promise<void> {
  return invoke<void>("store_clear_edit_state", {
    target_id: targetId,
  });
}

/**
 * R7a S7 «Restablecer» for a document page: drops the page's edited
 * file and its stored params, leaving the original untouched. Resolves
 * `true` when an edited file actually existed.
 */
export function removePageEdited(pageId: string): Promise<boolean> {
  return invoke<boolean>("store_remove_page_edited", {
    page_id: pageId,
  });
}

/**
 * R7a S7 «Restablecer» for a photo item (item-level edited file).
 */
export function removePhotoEdited(itemId: string): Promise<boolean> {
  return invoke<boolean>("store_remove_photo_edited", {
    item_id: itemId,
  });
}

export function registerFile(
  itemId: string,
  role: string,
  srcPath: string,
  pageId?: string,
  durationMs?: number,
): Promise<FileRow> {
  return invoke<FileRow>("store_register_file", {
    item_id: itemId,
    page_id: pageId ?? null,
    role,
    src_path: srcPath,
    duration_ms: durationMs ?? null,
  });
}

/**
 * T15 S6 read-only absolute path of a file registered to one item.
 * The backend reuses its `resolve_inside` confinement, so the result
 * can never escape the app files dir; unknown files and rows owned by
 * another item are rejected. Never modifies the original.
 */
export function resolveFilePath(itemId: string, relPath: string): Promise<string> {
  return invoke<string>("store_resolve_file", {
    item_id: itemId,
    rel_path: relPath,
  });
}

export function setConsent(itemId: string, update: ConsentUpdate): Promise<ConsentState> {
  return invoke<ConsentState>("store_set_consent", {
    item_id: itemId,
    status: update.status ?? null,
    start_ms: update.startMs ?? null,
    end_ms: update.endMs ?? null,
    clear_end_ms: update.clearEndMs ?? null,
    marked_later: update.markedLater ?? null,
    marked_by: update.markedBy ?? null,
    formula: update.formula ?? null,
    formula_version: update.formulaVersion ?? null,
    allow_transcription_service: update.allowTranscriptionService ?? null,
    allow_cloud_storage: update.allowCloudStorage ?? null,
    recovered_duration_ms: update.recoveredDurationMs ?? null,
    listened_fully: update.listenedFully ?? null,
  });
}

export function addMarker(itemId: string, ms: number, text: string): Promise<Marker> {
  return invoke<Marker>("store_add_marker", { item_id: itemId, ms, text });
}

export function listMarkers(itemId: string): Promise<Marker[]> {
  return invoke<Marker[]>("store_list_markers", { item_id: itemId });
}

export function getSetting(key: string): Promise<string | null> {
  return invoke<string | null>("store_get_setting", { key });
}

export function setSetting(key: string, value: string): Promise<void> {
  return invoke<void>("store_set_setting", { key, value });
}

export function recordExport(
  zipRelPath: string,
  fingerprint: string,
  itemIds: string[],
): Promise<ExportRecord> {
  return invoke<ExportRecord>("store_record_export", {
    zip_rel_path: zipRelPath,
    fingerprint,
    item_ids: itemIds,
  });
}

export function getExport(exportId: string): Promise<ExportRecord> {
  return invoke<ExportRecord>("store_get_export", { export_id: exportId });
}

export function confirmReceipt(exportId: string, code: string): Promise<ExportRecord> {
  return invoke<ExportRecord>("store_confirm_receipt", {
    export_id: exportId,
    code,
  });
}

/**
 * T28 S6/S7 «Anular confirmación»: returns a confirmed package to
 * unconfirmed so its bulk delete is no longer offered. Never deletes
 * anything: it only clears the confirmation timestamp.
 */
export function unconfirmReceipt(exportId: string): Promise<ExportRecord> {
  return invoke<ExportRecord>("store_unconfirm_receipt", {
    export_id: exportId,
  });
}

export function bulkDeleteCandidates(exportId: string): Promise<BulkCandidate[]> {
  return invoke<BulkCandidate[]>("store_bulk_delete_candidates", {
    export_id: exportId,
  });
}

export function listExports(batchId: string): Promise<ExportPackage[]> {
  return invoke<ExportPackage[]>("store_list_exports", {
    batch_id: batchId,
  });
}

export function bulkDelete(exportId: string): Promise<string[]> {
  return invoke<string[]>("store_bulk_delete", {
    export_id: exportId,
  });
}

export function deleteExport(exportId: string): Promise<void> {
  return invoke<void>("store_delete_export", {
    export_id: exportId,
  });
}

export function storeSetConsentFormula(formula: string): Promise<ConsentFormula> {
  return invoke<ConsentFormula>("store_set_consent_formula", {
    formula,
  });
}

/**
 * T42 S7 locally recognized text of one target (page id for
 * documents, item id for photos) with the model provenance behind
 * it. Phone-local, never exported; the native side drops it with
 * its page/item/batch.
 */
export interface OcrText {
  targetId: string;
  text: string;
  modelId: string;
  modelVersion: string;
  modelSha256: string;
  updatedAt: string;
}

/** Saves the recognized text of one target (overwrites any previous).
 * B1 S6: optional `keepModelId` makes the store write conditional and
 * atomic — when the existing row carries that model the write is a
 * no-op and resolves `false` (caller counts it as skipped). Auto writes
 * pass `keepModelId: "ocr"`; manual writes stay unconditional. */
export function setOcrText(
  targetId: string,
  text: string,
  modelId: string,
  modelVersion: string,
  modelSha256: string,
  opts?: { keepModelId?: string },
): Promise<boolean> {
  return invoke<boolean>("store_set_ocr_text", {
    target_id: targetId,
    text,
    model_id: modelId,
    model_version: modelVersion,
    model_sha256: modelSha256,
    keep_model_id: opts?.keepModelId ?? null,
  });
}

/** Reads the saved text of one target (null when never recognized). */
export function getOcrText(targetId: string): Promise<OcrText | null> {
  return invoke<OcrText | null>("store_get_ocr_text", {
    target_id: targetId,
  });
}

/** Drops the saved text of one target (best-effort, never throws). */
export function clearOcrText(targetId: string): Promise<void> {
  return invoke<void>("store_clear_ocr_text", {
    target_id: targetId,
  });
}

/**
 * R13 S7 bulk read for the «Texto» chip: every page id (documents)
 * and photo item id of one batch that has recognized text, with the
 * recognizing model. Read-only, one query; unknown batches reject.
 */
export interface OcrTarget {
  targetId: string;
  modelId: string;
}

export function listOcrTargets(batchId: string): Promise<OcrTarget[]> {
  return invoke<OcrTarget[]>("store_list_ocr_targets", {
    batch_id: batchId,
  });
}

/**
 * T6 S6 phone-local interview transcript (one row per interview item).
 * Saved by the transcription job (`persistTranscript`), read back by
 * the interview screen viewer; storing or clearing never bumps the
 * item revision and never enters the item digest (like `ocr_text`).
 */
export interface TranscriptSegment {
  startMs: number;
  endMs: number;
  text: string;
  speaker: string | null;
}

export interface TranscriptModel {
  modelId: string;
  modelVersion: string;
  modelSha256: string;
}

export interface StoredTranscript {
  itemId: string;
  segments: TranscriptSegment[];
  models: TranscriptModel[];
  diarized: boolean;
  createdAt: string;
  updatedAt: string;
}

/** Saves the transcript of one interview (overwrites any previous). */
export function setTranscript(
  itemId: string,
  segments: TranscriptSegment[],
  models: TranscriptModel[],
  diarized: boolean,
): Promise<StoredTranscript> {
  return invoke<StoredTranscript>("store_set_transcript", {
    item_id: itemId,
    segments,
    models,
    diarized,
  });
}

/** Reads the saved transcript of one interview (null when never transcribed). */
export function getTranscript(itemId: string): Promise<StoredTranscript | null> {
  return invoke<StoredTranscript | null>("store_get_transcript", {
    item_id: itemId,
  });
}

/** Drops the saved transcript of one interview (best-effort, never throws). */
export function clearTranscript(itemId: string): Promise<void> {
  return invoke<void>("store_clear_transcript", {
    item_id: itemId,
  });
}
