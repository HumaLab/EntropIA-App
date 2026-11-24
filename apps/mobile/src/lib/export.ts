/**
 * T6 Export helpers (S2f): typed wrappers over the Rust export commands
 * plus pure UI helpers (unit-tested). Store commands use snake_case args.
 */

import { invoke } from "@tauri-apps/api/core";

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
export function exportSummaryLine(plan: ExportPlan): string {
  const exporting = plan.toExport.length;
  const excluded = plan.excluded.length;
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
