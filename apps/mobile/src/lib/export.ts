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
