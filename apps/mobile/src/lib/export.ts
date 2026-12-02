/**
 * T6 Export helpers (S2f): typed wrappers over the Rust export commands
 * plus pure UI helpers (unit-tested). Store commands use snake_case args.
 */

import { invoke } from "@tauri-apps/api/core";
import type { Lang } from "./i18n";

export interface ExportPlanItem {
  id: string;
  title: string;
  itemType: string;
  revision: number;
  bytes: number;
}

export interface ExportExcluded {
  id: string;
  title: string;
  itemType: string;
  reason: string;
}

export interface ExportPlan {
  batchId: string;
  batchName: string;
  toExport: ExportPlanItem[];
  excluded: ExportExcluded[];
  totalBytes: number;
  freeBytes: number;
  /** Items with capture-sourced fields still pending review (R6 S6c). */
  unreviewedCount: number;
}

export interface ExportDone {
  exportId: string;
  zipRelPath: string;
  fingerprint: string;
  expectedReceipt: string;
  sizeBytes: number;
}

export function fetchExportPlan(batchId: string): Promise<ExportPlan> {
  return invoke<ExportPlan>("export_plan", { batch_id: batchId });
}

export function buildExportPackage(batchId: string): Promise<ExportDone> {
  return invoke<ExportDone>("export_build", { batch_id: batchId });
}

export interface PcExportDone {
  zipRelPath: string;
  sizeBytes: number;
}

/** Build the readable «para la PC» zip (R8): folders per item, no receipt. */
export function buildPcPackage(batchId: string, lang: Lang = "es"): Promise<PcExportDone> {
  return invoke<PcExportDone>("export_pc_build", { batch_id: batchId, lang });
}

/**
 * R8 share/save filename guard (mirrors the native `isExportFileName`):
 * only our own export zips, never a path. Rejects traversal first so
 * `x....pc.zip` cannot sneak through as a suffix match.
 */
export function isExportShareName(name: string | null | undefined): boolean {
  if (!name) return false;
  if (name.includes("/") || name.includes("\\") || name.includes("..")) return false;
  return name.endsWith(".entropia.zip") || name.endsWith(".pc.zip");
}

/** File name from a cache-relative `export/<name>.entropia.zip`. */
export function exportFileName(zipRelPath: string): string {
  const parts = zipRelPath.split("/");
  return parts[parts.length - 1] ?? zipRelPath;
}

/** 0–100 progress percent, clamped; empty totals stay at 0. */
export function progressPercent(current: number, total: number): number {
  if (!Number.isFinite(current) || !Number.isFinite(total) || total <= 0) return 0;
  const pct = (current / total) * 100;
  if (pct < 0) return 0;
  if (pct > 100) return 100;
  return Math.round(pct);
}

/** One-line summary: «3 para exportar · 1 excluido». */
export function exportSummaryLine(plan: ExportPlan, lang: Lang = "es"): string {
  const exporting = plan.toExport.length;
  const excluded = plan.excluded.length;
  if (lang === "en") {
    if (excluded === 0) return `${exporting} to export`;
    return `${exporting} to export · ${excluded} excluded`;
  }
  const exportingWord = exporting === 1 ? "para exportar" : "para exportar";
  const excludedWord = excluded === 1 ? "excluido" : "excluidos";
  if (excluded === 0) return `${exporting} ${exportingWord}`;
  return `${exporting} ${exportingWord} · ${excluded} ${excludedWord}`;
}

/** True when the package can be built (at least one exportable item). */
export function canBuildPackage(plan: ExportPlan): boolean {
  return plan.toExport.length > 0;
}

/**
 * R6 S6c warning for the Export screen: unconfirmed capture values are
 * omitted from the manifest, so the user sees how many items travel
 * with missing date/place. Empty when nothing is pending review.
 */
export function formatUnreviewedNotice(count: number, lang: Lang = "es"): string {
  const safe = Number.isFinite(count) && count > 0 ? Math.floor(count) : 0;
  if (safe === 0) return "";
  if (lang === "en") {
    if (safe === 1) return "1 item with unreviewed date or place: that field is not exported";
    return `${safe} items with unreviewed date or place: those fields are not exported`;
  }
  if (safe === 1) return "1 ítem con fecha o lugar sin revisar: no se exporta ese campo";
  return `${safe} ítems con fecha o lugar sin revisar: no se exportan esos campos`;
}

/**
 * Bulk-notice storage (T7/T8 fix): one setting per batch keeps the
 * «N ítems borrados…» notice after a bulk delete, across navigation
 * and restarts. The value is JSON: {"count": N, "packageCreatedAt": iso}.
 */
export function bulkNoticeKey(batchId: string): string {
  return `bulk.notice.${batchId}`;
}

export interface BulkNoticeValue {
  count: number;
  packageCreatedAt: string;
}

/** Serialize a bulk-delete notice for `store_set_setting`. */
export function buildBulkNotice(count: number, packageCreatedAt: string): string {
  return JSON.stringify({ count, packageCreatedAt });
}

/** Parse a stored bulk-delete notice; `null` when missing or corrupt. */
export function parseBulkNotice(raw: string | null | undefined): BulkNoticeValue | null {
  if (!raw) return null;
  try {
    const parsed: unknown = JSON.parse(raw);
    if (typeof parsed !== "object" || parsed === null) return null;
    const record = parsed as Record<string, unknown>;
    const count =
      typeof record.count === "number" ? Math.floor(record.count) : Number.NaN;
    const packageCreatedAt =
      typeof record.packageCreatedAt === "string" ? record.packageCreatedAt : "";
    if (!Number.isFinite(count) || count < 0 || !packageCreatedAt) return null;
    return { count, packageCreatedAt };
  } catch {
    return null;
  }
}

/**
 * Short `DD/MM HH:MM` taken straight from the stored RFC-3339 wall time.
 * Falls back to the raw string when it does not look like RFC-3339.
 */
export function formatShortDateTime(iso: string): string {
  const match = iso.match(/^(\d{4})-(\d{2})-(\d{2})[T ](\d{2}):(\d{2})/);
  if (!match) return iso;
  const [, , month, day, hour, minute] = match;
  return `${day}/${month} ${hour}:${minute}`;
}

/**
 * Persistent batch notice after a bulk delete, e.g.
 * «6 ítems borrados tras confirmar el acuse del paquete del 24/11 04:02.»
 */
export function formatBulkDeletedNotice(
  count: number,
  packageCreatedAt: string,
  lang: Lang = "es",
): string {
  const safe = Number.isFinite(count) && count >= 0 ? Math.floor(count) : 0;
  const when = formatShortDateTime(packageCreatedAt);
  if (lang === "en") {
    const item = safe === 1 ? "1 item" : `${safe} items`;
    return `${item} deleted after confirming the package receipt of ${when}.`;
  }
  const item = safe === 1 ? "1 ítem" : `${safe} ítems`;
  const verb = safe === 1 ? "borrado" : "borrados";
  return `${item} ${verb} tras confirmar el acuse del paquete del ${when}.`;
}

/**
 * Final two-tap bulk-delete confirmation: states the count, the batch
 * and that the files leave the phone — and that it only makes sense
 * when the package was actually imported in Lite/Pro (T28 S6: without
 * that import there is nothing to delete from).
 */
export function formatBulkConfirm(
  count: number,
  batchName: string,
  lang: Lang = "es",
): string {
  const safe = Number.isFinite(count) && count >= 0 ? Math.floor(count) : 0;
  const name = batchName.trim();
  if (lang === "en") {
    if (safe === 1)
      return `1 item from "${name}" will be deleted from the phone, with its files and the package. Only do this if the package was imported in EntropIA Lite or Pro. This cannot be undone.`;
    return `${safe} items from "${name}" will be deleted from the phone, with their files and the package. Only do this if the package was imported in EntropIA Lite or Pro. This cannot be undone.`;
  }
  if (safe === 1)
    return `Se va a borrar 1 ítem de "${name}" del teléfono, con sus archivos y el paquete. Solo tiene sentido si el paquete se importó en EntropIA Lite o Pro. Esto no se puede deshacer.`;
  return `Se van a borrar ${safe} ítems de "${name}" del teléfono, con sus archivos y el paquete. Solo tiene sentido si el paquete se importó en EntropIA Lite o Pro. Esto no se puede deshacer.`;
}

/** Stay rows the Export screen builds for the bulk-delete preview. */
export interface PackageStayLike {
  reason: "changed" | "consent" | "deleted" | string;
}

/**
 * True when a package has nothing left to delete because every item is
 * gone from the phone: no bulk candidates and at least one stay, all of
 * them `deleted`. Changed/consent stays mean items still exist.
 */
export function isPackageItemsGone(
  candidateCount: number,
  stays: PackageStayLike[],
): boolean {
  if (candidateCount !== 0) return false;
  if (stays.length === 0) return false;
  return stays.every((stay) => stay.reason === "deleted");
}

/** Minimal shape needed to decide whether the «last package» card is stale. */
export interface PackagePresenceLike {
  id: string;
  sizeBytes?: number;
}

/**
 * True when the «last generated package» card must disappear: its export
 * is no longer in the export list (bulk-deleted or package-deleted) or
 * its zip reads as 0 bytes. Compartir/Guardar must never point there.
 */
export function isDoneStale(
  doneExportId: string | null | undefined,
  packages: PackagePresenceLike[],
): boolean {
  if (!doneExportId) return false;
  const match = packages.find((pkg) => pkg.id === doneExportId);
  if (!match) return true;
  if (typeof match.sizeBytes === "number" && match.sizeBytes <= 0) return true;
  return false;
}

/** Fingerprint display: lowercase 8 hex or a placeholder. */
export function formatFingerprint(raw: string | null | undefined): string {
  const clean = (raw ?? "").trim().toLowerCase();
  return /^[0-9a-f]{8}$/.test(clean) ? clean : "…";
}

/** Normalize a typed receipt code: trim + lowercase (T7). */
export function normalizeReceiptCode(raw: string | null | undefined): string {
  return (raw ?? "").trim().toLowerCase();
}

/** True when the typed code is a complete 8-hex receipt. */
export function isReceiptCodeValid(raw: string | null | undefined): boolean {
  return /^[0-9a-f]{8}$/.test(normalizeReceiptCode(raw));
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

/**
 * True when a per-item delete needs its travel warning: no confirmed
 * package carries this item at its current revision (T7.4).
 */
export function needsTravelWarning(
  itemId: string,
  revision: number,
  packages: ExportPackage[],
): boolean {
  return !packages.some(
    (pkg) =>
      pkg.confirmedAt !== null &&
      pkg.items.some((entry) => entry.itemId === itemId && entry.revision === revision),
  );
}
