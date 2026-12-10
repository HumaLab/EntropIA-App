<!-- I6 S12 compact 9-row catalog (07 `s-modelos` + `ov-model`): one row
  per model with a status dot and a single ⋯ opening the BottomSheet
  (Descargar / Actualizar / Instalar desde archivo / Borrar), inline
  progress + Cancelar, «Descargar lo que falta» and the total space.
  Model delete is named + «Deshacer» 10 s through `pending-deletes`
  kind 'model' (S14); packages keep their armed confirmation. -->
<script lang="ts">
  import { SvelteSet } from "svelte/reactivity";
  import { currentStrings, getLang } from "./i18n";
  import { friendlyBackendError } from "./errors";
  import Icon from "./ui/Icon.svelte";
  import BottomSheet from "./ui/BottomSheet.svelte";
  import {
    cancelModelDownload,
    deleteModel,
    downloadModel,
    formatModelBytes,
    installFilesCounts,
    installModelFilesFromPicker,
    installModelFromFile,
    isDeleteVisible,
    isDownloadMissing,
    isModelUsable,
    listModels,
    missingModelsBytes,
    modelsUsage,
    selectMissingModels,
    type ModelInfo,
  } from "./models";
  import {
    deletionSucceeded,
    isDownloadActive,
    showUpdateBanner,
    isUpdateOffer,
  } from "./models-download";
  import {
    schedulePendingDelete,
    subscribePending,
    type PendingRecord,
  } from "./pending-deletes";
  import { showSnack } from "./snackbar";
  import { isRecordPending } from "./item-delete";

  const s = currentStrings();

  interface Props {
    onBack: () => void;
    /**
     * R2-008 id the screen must download on mount (the Settings hint
     * hands the job over instead of firing and forgetting). Owned here:
     * progress, Cancel and the failure message all live on this screen.
     */
    autoStartId?: string | null;
  }

  let { onBack, autoStartId = null }: Props = $props();
  let autoStarted = $state(false);

  let loading = $state(true);
  let loadError = $state<string | null>(null);
  let models = $state<ModelInfo[]>([]);
  let usage = $state<number | null>(null);
  let busy = $state<Record<string, boolean>>({});
  let downloading = new SvelteSet<string>();
  let sheetId = $state<string | null>(null);
  let error = $state<string | null>(null);
  let notice = $state<string | null>(null);
  let pollTimer: ReturnType<typeof setInterval> | null = null;
  // I4/I6 S14: rows hiding behind a deferred delete filter out until
  // expiry, undo or recovery settles them (same marks App filters).
  let pendingList = $state<PendingRecord[]>([]);
  let downloadAllBusy = $state(false);

  const visibleModels = $derived(
    models.filter((model) => !isRecordPending(pendingList, "model", model.id)),
  );
  const installedCount = $derived(models.filter((model) => model.status === "installed").length);
  const missingList = $derived(selectMissingModels(models));
  const sheetModel = $derived(models.find((model) => model.id === sheetId) ?? null);

  function statusLabel(model: ModelInfo): string {
    switch (model.status) {
      case "installed":
        return s.modelStatusInstalled;
      case "partial":
        return s.modelStatusPartial;
      case "corrupt":
        return s.modelStatusCorrupt;
      default:
        return s.modelStatusNotInstalled;
    }
  }

  function tierLabel(model: ModelInfo): string {
    return model.tier === "advanced" ? s.mlModeAdvanced : s.mlModeSmart;
  }

  function progressPercent(model: ModelInfo): number {
    return Math.round(
      (model.status === "partial" && model.totalBytes > 0
        ? Math.min(1, Math.max(0, model.bytesDone / model.totalBytes))
        : model.status === "installed"
          ? 1
          : 0) * 100,
    );
  }

  /** Status-dot class for the compact row (07 `dotst`). */
  function dotClass(model: ModelInfo): "ok" | "upd" | "no" {
    if (model.status === "installed" && !isUpdateOffer(model)) return "ok";
    if (model.status === "installed" || model.status === "partial") return "upd";
    return "no";
  }

  /** Sheet primary action label: Descargar (size) / Actualizar / none. */
  function primaryLabel(model: ModelInfo): string | null {
    if (isUpdateOffer(model)) return s.modelUpdate;
    if (isDownloadMissing(model)) {
      return `${s.modelDownload} (${formatModelBytes(model.totalBytes)})`;
    }
    return null;
  }

  function modelMenuLabel(model: ModelInfo): string {
    return s.modelMenuLabel.replace("{name}", model.displayName);
  }

  function statusLine(): string {
    const missing = models.length - installedCount;
    if (models.length > 0 && missing === 0) return s.modelsAllInstalled;
    return s.modelsSomeMissing
      .replace("{done}", String(installedCount))
      .replace("{total}", String(models.length))
      .replace("{missing}", String(missing));
  }

  async function refresh(): Promise<void> {
    try {
      models = await listModels();
    } catch (failure) {
      loadError = friendlyBackendError(failure, getLang());
      return;
    }
    try {
      usage = (await modelsUsage()).bytes;
    } catch {
      usage = null;
    }
    // Settle the poll loop: a download that stopped being partial is done.
    // Keep polling while any entry is partial: the job may have started
    // from the Settings hint (outside this screen).
    for (const id of Array.from(downloading)) {
      const current = models.find((model) => model.id === id);
      if (!current || current.status !== "partial") downloading.delete(id);
    }
    if (downloading.size === 0 && !models.some((model) => model.status === "partial")) {
      stopPolling();
    } else {
      startPolling();
    }
  }

  function startPolling(): void {
    if (pollTimer !== null) return;
    pollTimer = setInterval(() => void refresh(), 1000);
  }

  function stopPolling(): void {
    if (pollTimer !== null) clearInterval(pollTimer);
    pollTimer = null;
  }

  async function load(): Promise<void> {
    loading = true;
    loadError = null;
    try {
      await refresh();
    } finally {
      loading = false;
    }
    // R2-008 the handed-over hint download starts exactly once, owned
    // by this screen (never when already usable or already running).
    if (!autoStarted && autoStartId != null) {
      autoStarted = true;
      const target = models.find((model) => model.id === autoStartId);
      if (target != null && !isModelUsable(target) && !isDownloadActive(target, downloading)) {
        void startDownload(target.id);
      }
    }
  }

  /**
   * R2-008/R3-002 Cancel is backend-driven, not job-driven: any
   * `partial` entry (a job started from the Settings hint included)
   * offers Cancel, so a running download never reads as a fresh
   * Download that fails with «already running».
   */
  function showCancel(model: ModelInfo): boolean {
    return isDownloadActive(model, downloading);
  }

  function setBusy(id: string, on: boolean): void {
    busy = { ...busy, [id]: on };
  }

  function closeSheet(): void {
    sheetId = null;
  }

  async function startDownload(id: string): Promise<void> {
    if (busy[id]) return;
    setBusy(id, true);
    error = null;
    notice = null;
    if (sheetId === id) closeSheet();
    downloading.add(id);
    startPolling();
    try {
      const outcome = await downloadModel(id);
      if (outcome.status === "failed") {
        error = friendlyBackendError(outcome.reason ?? "No se pudo descargar el modelo", getLang());
      } else if (outcome.status === "checksumMismatch") {
        error = s.modelChecksumError;
      }
    } catch (failure) {
      error = friendlyBackendError(failure, getLang());
    } finally {
      downloading.delete(id);
      setBusy(id, false);
      await refresh();
    }
  }

  /** I6 S12 «Descargar lo que falta»: every missing entry in order. */
  async function downloadMissing(): Promise<void> {
    if (downloadAllBusy) return;
    const targets = selectMissingModels(models).filter(
      (entry) => !isDownloadActive(entry, downloading),
    );
    if (targets.length === 0) return;
    downloadAllBusy = true;
    error = null;
    notice = null;
    try {
      for (const target of targets) {
        await startDownload(target.id);
      }
    } finally {
      downloadAllBusy = false;
    }
  }

  async function cancelDownload(id: string): Promise<void> {
    try {
      await cancelModelDownload(id);
    } catch (failure) {
      error = friendlyBackendError(failure, getLang());
    } finally {
      downloading.delete(id);
      await refresh();
    }
  }

  async function installFromFile(id: string): Promise<void> {
    if (busy[id]) return;
    setBusy(id, true);
    error = null;
    notice = null;
    closeSheet();
    try {
      const outcome = await installModelFromFile(id);
      if (outcome.status === "installed") {
        notice = s.modelInstalledOk;
      } else if (outcome.status === "checksumMismatch") {
        error = s.modelChecksumError;
      } else if (outcome.status === "failed") {
        error = friendlyBackendError(outcome.reason ?? "No se pudo instalar el modelo", getLang());
      }
    } catch (failure) {
      error = friendlyBackendError(failure, getLang());
    } finally {
      setBusy(id, false);
      await refresh();
    }
  }

  /**
   * T53 S4/S7 multi-file picker install (models with several files):
   * the native picker takes several files at once, matches each to
   * the catalog by name and keeps the verified subset (resumable).
   * The receipt reads «installed n of m files» plus the still-missing
   * and the skipped unknown names.
   */
  async function installFilesFromPicker(id: string): Promise<void> {
    if (busy[id]) return;
    setBusy(id, true);
    error = null;
    notice = null;
    closeSheet();
    try {
      const outcome = await installModelFilesFromPicker(id);
      const { done, total } = installFilesCounts(outcome);
      const missing = (outcome.missing ?? []).join(", ");
      const skipped = (outcome.unknown ?? []).join(", ");
      const progress = s.modelInstallFilesProgress
        .replace("{done}", String(done))
        .replace("{total}", String(total));
      const missingLine = missing
        ? ` ${s.modelInstallFilesMissing.replace("{names}", missing)}`
        : "";
      const skippedLine = skipped
        ? ` ${s.modelInstallFilesUnknown.replace("{names}", skipped)}`
        : "";
      if (outcome.status === "installed") {
        notice = `${s.modelInstalledOk}${skippedLine}`;
      } else if (outcome.status === "partial") {
        notice = `${progress}${missingLine}${skippedLine}`;
      } else if (outcome.status === "checksumMismatch") {
        error = `${s.modelChecksumError} ${progress}${missingLine}${skippedLine}`.trim();
      } else if (outcome.status === "failed") {
        const cause = friendlyBackendError(
          outcome.reason ?? "No se pudo instalar el modelo",
          getLang(),
        );
        error = `${cause} ${progress}${missingLine}${skippedLine}`.trim();
      }
    } catch (failure) {
      error = friendlyBackendError(failure, getLang());
    } finally {
      setBusy(id, false);
      await refresh();
    }
  }

  /**
   * I6 S14 named model delete with real «Deshacer» (10 s): the row
   * hides at once, expiry runs the real delete, «Deshacer» restores
   * it. A kill mid-window completes at the next startup (App wires
   * the model executor in `recoverPendingDeletes`).
   */
  async function removeModel(model: ModelInfo): Promise<void> {
    if (busy[model.id] || isRecordPending(pendingList, "model", model.id)) return;
    const label = model.displayName;
    closeSheet();
    error = null;
    notice = null;
    await schedulePendingDelete("model", model.id, label, async () => {
      // R3-003 the `deleted` flag is the success signal: the backend
      // answers `{deleted:false}` when it removed nothing, which must
      // read as a failure and refresh the usage, never as «borrado».
      // T37: a real failure (rejection or `deleted:false`) shows an
      // error snackbar/notice instead of failing silently.
      try {
        const outcome = await deleteModel(model.id);
        if (!deletionSucceeded(outcome)) throw new Error("deleted:false");
      } catch (failure) {
        const message =
          failure instanceof Error && failure.message === "deleted:false"
            ? friendlyBackendError("No se pudo borrar el modelo", getLang())
            : friendlyBackendError(failure, getLang());
        error = message;
        showSnack({ message });
      }
      await refresh();
    });
  }

  $effect(() => {
    void load();
    const unsubscribe = subscribePending((records) => {
      pendingList = records;
    });
    return () => {
      stopPolling();
      unsubscribe();
    };
  });
</script>

<div class="models">
  <div class="models-head">
    <button type="button" class="btn btn-ghost" onclick={onBack}>
      <Icon name="back" size={18} />{s.modelsBack}
    </button>
    <h3 class="eyebrow">{s.modelsTitle}</h3>
  </div>
  {#if usage !== null}
    <p class="meta" role="status">{s.spaceUsed}: {formatModelBytes(usage)}</p>
  {/if}

  {#if loading}
    <p class="loading" role="status">{s.loading}</p>
    <div class="skeleton" aria-hidden="true"></div>
  {:else if loadError}
    <div class="banner banner-danger" role="alert">
      <Icon name="warning" size={18} /><span>{loadError}</span>
    </div>
    <button type="button" class="btn btn-ghost" onclick={() => void load()}>{s.retry}</button>
  {:else}
    <div class="banner banner-info" role="status">
      <Icon name="info" size={18} /><span>{statusLine()}</span>
    </div>
    <ul class="mlist">
      {#each visibleModels as model (model.id)}
        {@const pct = progressPercent(model)}
        <li class="mrow">
          <span class="dotst {dotClass(model)}" aria-hidden="true"></span>
          <span class="row-text">
            <strong>{model.displayName}</strong>
            <small>
              {tierLabel(model)} · {formatModelBytes(model.totalBytes)} · {model.license} · {statusLabel(model)}
            </small>
            {#if showCancel(model)}
              <span class="mprog">
                <span
                  class="meter"
                  role="progressbar"
                  aria-valuemin={0}
                  aria-valuemax={100}
                  aria-valuenow={pct}
                  aria-label={model.displayName}
                >
                  <i style={`width: ${pct}%`}></i>
                </span>
                <small class="meta" aria-live="polite">{pct} %</small>
              </span>
            {/if}
            {#if showUpdateBanner(model, downloading)}
              <small class="meta" role="status">
                {s.modelUpdateAvailable} · {formatModelBytes(model.totalBytes)}
              </small>
            {/if}
          </span>
          {#if showCancel(model)}
            <button
              type="button"
              class="btn btn-secondary mcancel"
              onclick={() => void cancelDownload(model.id)}
            >
              <Icon name="close" size={18} />{s.modelCancel}
            </button>
          {/if}
          <button
            type="button"
            class="icon-btn"
            aria-label={modelMenuLabel(model)}
            aria-haspopup="dialog"
            onclick={() => (sheetId = model.id)}
            disabled={busy[model.id] === true}
          >
            <Icon name="dots" />
          </button>
        </li>
      {/each}
    </ul>

    {#if missingList.length > 0}
      <button
        type="button"
        class="btn btn-primary block"
        onclick={() => void downloadMissing()}
        disabled={downloadAllBusy}
      >
        <Icon name="down" size={20} />{s.modelsDownloadMissing.replace(
          "{size}",
          formatModelBytes(missingModelsBytes(models)),
        )}
      </button>
    {/if}
    {#if error}
      <div class="banner banner-danger" role="alert">
        <Icon name="warning" size={18} /><span>{error}</span>
      </div>
    {/if}
    {#if notice}
      <div class="banner banner-success" role="status">
        <Icon name="check" size={18} /><span>{notice}</span>
      </div>
    {/if}
  {/if}
</div>

<BottomSheet open={sheetId !== null} label={sheetModel?.displayName ?? s.modelsTitle} onClose={closeSheet}>
  {#if sheetModel}
    {@const target = sheetModel}
    <h3 class="sheet-title">{target.displayName}</h3>
    <p class="meta sheet-meta">
      {tierLabel(target)} · {formatModelBytes(target.totalBytes)} · {target.license}
    </p>
    {#if primaryLabel(target)}
      <button
        type="button"
        class="btn btn-primary block"
        onclick={() => void startDownload(target.id)}
        disabled={busy[target.id] === true}
      >
        {primaryLabel(target)}
      </button>
      <div class="sheet-gap"></div>
    {/if}
    <button
      type="button"
      class="btn btn-secondary block"
      onclick={() =>
        void (target.files.length > 1
          ? installFilesFromPicker(target.id)
          : installFromFile(target.id))
      }
      disabled={busy[target.id] === true}
    >
      {s.modelInstallFile}
    </button>
    <div class="sheet-gap"></div>
    {#if isDeleteVisible(target)}
      <button
        type="button"
        class="btn btn-danger block"
        onclick={() => void removeModel(target)}
        disabled={busy[target.id] === true}
      >
        <Icon name="trash" size={20} />{s.modelDelete}
      </button>
      <div class="sheet-gap"></div>
    {/if}
    <button type="button" class="btn btn-ghost block" onclick={closeSheet}>
      {s.cancel}
    </button>
  {/if}
</BottomSheet>

<style>
  .models {
    display: flex;
    flex-direction: column;
    gap: var(--sp-3);
  }

  .models-head {
    display: flex;
    align-items: center;
    gap: var(--sp-2);
  }

  .mlist {
    list-style: none;
    margin: 0;
    padding: 0;
    display: flex;
    flex-direction: column;
  }

  .mrow {
    display: flex;
    align-items: center;
    gap: var(--sp-2);
    min-height: var(--touch-min);
    padding: var(--sp-2) var(--sp-1);
    border-top: 1px solid var(--hair);
  }

  .mrow .row-text {
    flex: 1 1 auto;
    min-width: 0;
  }

  /* Status dot (07 `dotst`): green installed, amber update/partial, red missing. */
  .dotst {
    flex: none;
    width: 12px;
    height: 12px;
    border-radius: var(--rfull);
  }

  .dotst.ok {
    background: var(--ok);
  }

  .dotst.upd {
    background: var(--warn);
  }

  .dotst.no {
    background: var(--bad);
  }

  .mprog {
    display: flex;
    align-items: center;
    gap: var(--sp-2);
    margin-top: var(--sp-1);
  }

  .mprog .meter {
    flex: 1 1 auto;
    min-width: 0;
  }

  .mcancel {
    flex: none;
  }

  .sheet-meta {
    margin: 0 0 var(--sp-3);
  }

  .sheet-gap {
    height: var(--sp-2);
  }
</style>
