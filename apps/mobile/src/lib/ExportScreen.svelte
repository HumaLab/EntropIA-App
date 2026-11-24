<script lang="ts">
  import { onMount } from "svelte";
  import { listen } from "@tauri-apps/api/event";
  import { formatSpace } from "./batches";
  import { currentStrings } from "./i18n";
  import {
    buildExportPackage,
    canBuildPackage,
    exportFileName,
    exportSummaryLine,
    fetchExportPlan,
    formatFingerprint,
    progressPercent,
    type ExportDone,
    type ExportPlan,
  } from "./export";
  import { itemTypeLabel } from "./items";
  import { saveExport, shareExport } from "./capture";

  const s = currentStrings();

  let { batchId }: { batchId: string } = $props();

  let plan = $state<ExportPlan | null>(null);
  let loading = $state(true);
  let loadError = $state<string | null>(null);
  let building = $state(false);
  let buildError = $state<string | null>(null);
  let done = $state<ExportDone | null>(null);
  let progress = $state({ current: 0, total: 1 });
  let shareBusy = $state(false);
  let shareError = $state<string | null>(null);
  let savedNote = $state<string | null>(null);

  function message(error: unknown): string {
    if (typeof error === "string") return error;
    if (error !== null && typeof error === "object" && "message" in error) {
      return String((error as { message: unknown }).message);
    }
    return String(error);
  }

  async function load(): Promise<void> {
    loading = true;
    loadError = null;
    try {
      plan = await fetchExportPlan(batchId);
    } catch (error) {
      loadError = message(error);
    } finally {
      loading = false;
    }
  }

  async function build(): Promise<void> {
    if (building) return;
    building = true;
    buildError = null;
    done = null;
    progress = { current: 0, total: 1 };
    try {
      done = await buildExportPackage(batchId);
      plan = await fetchExportPlan(batchId);
    } catch (error) {
      buildError = message(error);
    } finally {
      building = false;
    }
  }

  async function share(): Promise<void> {
    if (!done || shareBusy) return;
    shareBusy = true;
    shareError = null;
    savedNote = null;
    try {
      await shareExport(exportFileName(done.zipRelPath));
    } catch (error) {
      shareError = message(error);
    } finally {
      shareBusy = false;
    }
  }

  async function save(): Promise<void> {
    if (!done || shareBusy) return;
    shareBusy = true;
    shareError = null;
    savedNote = null;
    try {
      await saveExport(exportFileName(done.zipRelPath));
      savedNote = s.exportSaved;
    } catch (error) {
      shareError = message(error);
    } finally {
      shareBusy = false;
    }
  }

  onMount(() => {
    void load();
    let unlisten: (() => void) | null = null;
    (async () => {
      try {
        unlisten = await listen<{ current: number; total: number }>(
          "export-progress",
          (event) => {
            progress = event.payload;
          },
        );
      } catch {
        unlisten = null;
      }
    })();
    return () => {
      if (unlisten) unlisten();
    };
  });
</script>

<section aria-label={s.exportTitle}>
  <h2>{s.exportTitle}</h2>
  {#if loading}
    <p>{s.loading}</p>
  {:else if loadError || !plan}
    <p class="error" role="alert">{loadError ?? s.loadError}</p>
    <button onclick={() => void load()}>{s.retry}</button>
  {:else}
    {@const p = plan}
    <p>{exportSummaryLine(p)}</p>
    <h3>{s.exportToExport} ({p.toExport.length})</h3>
    {#if p.toExport.length === 0}
      <p>{s.exportNoContent}</p>
    {:else}
      <ul>
        {#each p.toExport as item (item.id)}
          <li>
            {itemTypeLabel(item.itemType)} · {item.title} · {s.revisionLabel}
            {item.revision} · {formatSpace(item.bytes)}
          </li>
        {/each}
      </ul>
    {/if}
    <h3>{s.exportExcluded} ({p.excluded.length})</h3>
    {#if p.excluded.length === 0}
      <p>{s.exportEmptyExcluded}</p>
    {:else}
      <ul>
        {#each p.excluded as item (item.id)}
          <li>{itemTypeLabel(item.itemType)} · {item.title} · {item.reason}</li>
        {/each}
      </ul>
    {/if}
    <p>{s.exportTotalSize}: {formatSpace(p.totalBytes)}</p>
    <p>{s.exportFreeSpace}: {formatSpace(p.freeBytes)}</p>
    <button onclick={() => void build()} disabled={building || !canBuildPackage(p)}>
      {building ? s.exportGenerating : s.exportGenerate}
    </button>
    {#if building}
      <p>{progressPercent(progress.current, progress.total)} %</p>
      <progress value={progress.current} max={Math.max(1, progress.total)}></progress>
    {/if}
    {#if buildError}
      <p class="error" role="alert">{buildError}</p>
    {/if}
    {#if done}
      {@const result = done}
      <h3>{exportFileName(result.zipRelPath)}</h3>
      <p>{s.exportFingerprint}: {formatFingerprint(result.fingerprint)}</p>
      <p>{s.exportSize}: {formatSpace(result.sizeBytes)}</p>
      <p>{s.exportReceipt}: {formatFingerprint(result.expectedReceipt)}</p>
      <div class="buttons">
        <button onclick={() => void share()} disabled={shareBusy}>{s.exportShare}</button>
        <button onclick={() => void save()} disabled={shareBusy}>{s.exportSave}</button>
      </div>
      {#if shareError}
        <p class="error" role="alert">{shareError}</p>
      {/if}
      {#if savedNote}
        <p>{savedNote}</p>
      {/if}
    {/if}
  {/if}
</section>

<style>
  section {
    width: min(28rem, 100%);
  }

  h3 {
    font-size: 1rem;
    margin: 1rem 0 0;
  }

  .buttons {
    display: flex;
    gap: 0.5rem;
    margin-top: 0.5rem;
  }

  button {
    padding: 0.5rem 1rem;
    font-size: 1rem;
  }

  .error {
    color: #b00020;
  }

  ul {
    margin: 0.5rem 0;
    padding-left: 1.25rem;
  }

  li {
    margin-bottom: 0.25rem;
  }
</style>
