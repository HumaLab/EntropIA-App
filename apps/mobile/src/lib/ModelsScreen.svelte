<script lang="ts">
  import { SvelteSet } from "svelte/reactivity";
  import { currentStrings, getLang } from "./i18n";
  import { friendlyBackendError } from "./errors";
  import Icon from "./ui/Icon.svelte";
  import {
    cancelModelDownload,
    deleteModel,
    downloadModel,
    downloadFraction,
    formatModelBytes,
    installFilesCounts,
    installModelFilesFromPicker,
    installModelFromFile,
    isDeleteVisible,
    isModelUsable,
    listModels,
    modelsUsage,
    modelTaskLabel,
    type ModelInfo,
  } from "./models";
  import { deletionSucceeded, isDownloadActive, isUpdateOffer, showUpdateBanner } from "./models-download";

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
  let armedDelete = $state<string | null>(null);
  let error = $state<string | null>(null);
  let notice = $state<string | null>(null);
  let pollTimer: ReturnType<typeof setInterval> | null = null;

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
    return Math.round(downloadFraction(model) * 100);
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

  async function startDownload(id: string): Promise<void> {
    if (busy[id]) return;
    setBusy(id, true);
    error = null;
    notice = null;
    armedDelete = null;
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
    armedDelete = null;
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
    armedDelete = null;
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

  async function removeModel(id: string): Promise<void> {
    if (busy[id]) return;
    if (armedDelete !== id) {
      armedDelete = id;
      return;
    }
    armedDelete = null;
    setBusy(id, true);
    error = null;
    notice = null;
    try {
      // R3-003 the `deleted` flag is the success signal: the backend
      // answers `{deleted:false}` when it removed nothing, which must
      // read as a failure and refresh the usage, never as «borrado».
      const outcome = await deleteModel(id);
      if (deletionSucceeded(outcome)) {
        notice = s.modelDeleted;
      } else {
        error = friendlyBackendError("No se pudo borrar el modelo", getLang());
      }
    } catch (failure) {
      error = friendlyBackendError(failure, getLang());
    } finally {
      setBusy(id, false);
      await refresh();
    }
  }

  $effect(() => {
    void load();
    return () => stopPolling();
  });
</script>

<div class="models">
  <div class="models-head">
    <button type="button" class="btn btn-ghost" onclick={onBack}>
      <Icon name="back" size={18} />{s.modelsBack}
    </button>
    <h3 class="eyebrow">{s.modelsTitle}</h3>
  </div>

  {#if loading}
    <p class="loading" role="status">{s.loading}</p>
    <div class="skeleton" aria-hidden="true"></div>
  {:else if loadError}
    <div class="banner banner-danger" role="alert">
      <Icon name="warning" size={18} /><span>{loadError}</span>
    </div>
    <button type="button" class="btn btn-ghost" onclick={() => void load()}>{s.retry}</button>
  {:else}
    {#each models as model (model.id)}
      {@const pct = progressPercent(model)}
      <section class="card" aria-label={model.displayName}>
        <h4 class="model-name">{model.displayName}</h4>
        <p class="meta">{modelTaskLabel(model.task, getLang())} · {tierLabel(model)} · {formatModelBytes(model.totalBytes)}</p>
        <p class="meta">{s.modelLicenseLabel}: {model.license}</p>
        <p class="model-status" role="status">
          {#if model.status === "installed"}
            <Icon name="check" size={16} />
          {:else if model.status === "corrupt"}
            <Icon name="warning" size={16} />
          {:else}
            <Icon name="info" size={16} />
          {/if}
          <span>{statusLabel(model)}</span>
        </p>
        {#if model.status === "partial"}
          <div
            class="meter"
            role="progressbar"
            aria-valuemin={0}
            aria-valuemax={100}
            aria-valuenow={pct}
            aria-label={model.displayName}
          >
            <i style={`width: ${pct}%`}></i>
          </div>
          <p class="meta progress-line" aria-live="polite">{pct} %</p>
        {/if}
        {#if showUpdateBanner(model, downloading)}
          <p class="meta update-line" role="status">
            {s.modelUpdateAvailable} · {formatModelBytes(model.totalBytes)}
          </p>
        {/if}
        <div class="model-actions">
          {#if showCancel(model)}
            <button
              type="button"
              class="btn btn-secondary"
              onclick={() => void cancelDownload(model.id)}
            >
              <Icon name="close" size={18} />{s.modelCancel}
            </button>
          {:else if isUpdateOffer(model)}
            <button
              type="button"
              class="btn btn-secondary"
              onclick={() => void startDownload(model.id)}
              disabled={busy[model.id] === true}
            >
              {s.modelUpdate}
            </button>
          {:else if !isModelUsable(model)}
            <button
              type="button"
              class="btn btn-secondary"
              onclick={() => void startDownload(model.id)}
              disabled={busy[model.id] === true}
            >
              {s.modelDownload}
            </button>
          {/if}
          <button
            type="button"
            class="btn btn-ghost"
            onclick={() =>
              void (model.files.length > 1
                ? installFilesFromPicker(model.id)
                : installFromFile(model.id))
            }
            disabled={busy[model.id] === true}
          >
            {s.modelInstallFile}
          </button>
          {#if isDeleteVisible(model)}
            <button
              type="button"
              class="btn btn-ghost btn-danger"
              onclick={() => void removeModel(model.id)}
              disabled={busy[model.id] === true}
            >
              <Icon name="trash" size={18} />{armedDelete === model.id ? s.deleteModelArmed : s.modelDelete}
            </button>
          {/if}
        </div>
      </section>
    {/each}

    {#if usage !== null}
      <p class="meta" role="status">{s.spaceUsed}: {formatModelBytes(usage)}</p>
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

  .model-name {
    margin: 0 0 var(--sp-1);
    font-size: var(--fs-base);
  }

  .model-status {
    display: flex;
    align-items: center;
    gap: var(--sp-1);
    font-size: var(--fs-sm);
  }

  .model-actions {
    display: flex;
    flex-wrap: wrap;
    gap: var(--sp-2);
    margin-top: var(--sp-2);
  }
</style>
