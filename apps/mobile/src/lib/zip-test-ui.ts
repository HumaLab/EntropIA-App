/**
 * Pure helpers for the phase-0 Zip64 test UI (S8e/S8f).
 *
 * `App.svelte` owns the Tauri commands; everything that formats the
 * reported numbers lives here so it can be unit-tested without a phone.
 */

export interface TestPayloadReport {
  filesCount: number;
  totalBytes: number;
  elapsedMs: number;
  freeBeforeBytes: number;
  freeAfterBytes: number;
}

export interface TestZipReport {
  entries: number;
  zipBytes: number;
  elapsedMs: number;
  peakHeapBytes: number;
  freeBeforeBytes: number;
  freeAfterBytes: number;
  path: string;
}

export interface TestSaveReport {
  bytesWritten: number;
  elapsedMs: number;
}

/** File size in GB with one decimal, e.g. `4.5 GB`. */
export function formatGigabytes(bytes: number): string {
  return `${(bytes / 1073741824).toFixed(1)} GB`;
}

/** Peak Java heap in MB with one decimal, e.g. `32.0 MB`. */
export function formatHeapMegabytes(bytes: number): string {
  return `${(bytes / 1048576).toFixed(1)} MB`;
}

/** Duration in Spanish: `45 s` or `3 min 12 s`. */
export function formatDuration(ms: number): string {
  const totalSeconds = Math.max(0, Math.round(ms / 1000));
  const minutes = Math.floor(totalSeconds / 60);
  const seconds = totalSeconds % 60;
  if (minutes === 0) return `${seconds} s`;
  return `${minutes} min ${seconds} s`;
}

/** Spanish one-liner for the generated payload report (S8e). */
export function payloadSummary(report: TestPayloadReport): string {
  return (
    `Datos listos: ${report.filesCount} archivos, ${formatGigabytes(report.totalBytes)} ` +
    `en ${formatDuration(report.elapsedMs)}. ` +
    `Espacio libre: ${formatGigabytes(report.freeBeforeBytes)} → ${formatGigabytes(report.freeAfterBytes)}.`
  );
}

/** Spanish one-liner for the built zip report (S8e). */
export function zipSummary(report: TestZipReport): string {
  return (
    `Zip listo: ${report.entries} entradas, ${formatGigabytes(report.zipBytes)} ` +
    `en ${formatDuration(report.elapsedMs)}. ` +
    `Pico de heap: ${formatHeapMegabytes(report.peakHeapBytes)}. ` +
    `Espacio libre: ${formatGigabytes(report.freeBeforeBytes)} → ${formatGigabytes(report.freeAfterBytes)}.`
  );
}

/** Spanish one-liner for the SAF save report (S8f). */
export function saveSummary(report: TestSaveReport): string {
  return (
    `Zip guardado: ${formatGigabytes(report.bytesWritten)} ` +
    `en ${formatDuration(report.elapsedMs)}.`
  );
}
