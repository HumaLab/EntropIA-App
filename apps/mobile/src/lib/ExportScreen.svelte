<script lang="ts">
  import { onMount } from "svelte";
  import { listen } from "@tauri-apps/api/event";
  import { formatSpace } from "./batches";
  import { currentStrings, getLang, lang } from "./i18n";
  import { friendlyBackendError } from "./errors";
  import {
    buildBulkNotice,
    buildExportPackage,
    bulkNoticeKey,
    canBuildPackage,
    exportFileName,
    exportSummaryLine,
    fetchExportPlan,
    formatBulkConfirm,
    formatFingerprint,
    isDoneStale,
    isPackageItemsGone,
    isReceiptCodeValid,
    normalizeReceiptCode,
    progressPercent,
    type ExportDone,
    type ExportPackage,
    type ExportPlan,
  } from "./export";
  import { formatItemDate, itemTypeLabel } from "./items";
  import {
    bulkDelete,
    bulkDeleteCandidates,
    confirmReceipt,
    deleteExport,
    getItem,
    listExports,
    setSetting,
  } from "./store";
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

  interface StayRow {
    id: string;
    title: string;
    reason: "changed" | "consent" | "deleted";
    exportedRevision: number;
    currentRevision: number | null;
  }

  interface PackageView {
    pkg: ExportPackage;
    code: string;
    confirmBusy: boolean;
    confirmError: string | null;
    mismatch: boolean;
    itemsGone: boolean;
    candidates: { id: string; title: string; revision: number }[];
    stays: StayRow[];
    detailLoaded: boolean;
    detailError: string | null;
    bulkArmed: boolean;
    bulkBusy: boolean;
    bulkDone: boolean;
    deleteArmed: boolean;
    deleteBusy: boolean;
  }

  let packages = $state<PackageView[]>([]);
  let packagesNote = $state<string | null>(null);

  function failureMessage(failure: unknown): string {
    return friendlyBackendError(failure, getLang());
  }

  async function load(): Promise<void> {
    loading = true;
    loadError = null;
    try {
      const [freshPlan, freshPackages] = await Promise.all([
        fetchExportPlan(batchId),
        listExports(batchId).catch(() => [] as ExportPackage[]),
      ]);
      plan = freshPlan;
      if (done && isDoneStale(done.exportId, freshPackages)) {
        // Its zip is gone (bulk or package delete): Compartir/Guardar
        // must never point at it.
        done = null;
        savedNote = null;
        shareError = null;
      }
      packages = freshPackages.map((pkg) => ({
        pkg,
        code: "",
        confirmBusy: false,
        confirmError: null,
        mismatch: false,
        itemsGone: false,
        candidates: [],
        stays: [],
        detailLoaded: false,
        detailError: null,
        bulkArmed: false,
        bulkBusy: false,
        bulkDone: false,
        deleteArmed: false,
        deleteBusy: false,
      }));
      for (const view of packages) {
        void loadDetail(view);
      }
    } catch (error) {
      loadError = failureMessage(error);
    } finally {
      loading = false;
    }
  }

  async function loadDetail(view: PackageView): Promise<void> {
    view.detailError = null;
    try {
      const deletable = await bulkDeleteCandidates(view.pkg.id);
      const deletableIds = new Set(deletable.map((c) => c.itemId));
      const candidates: PackageView["candidates"] = [];
      const stays: StayRow[] = [];
      for (const entry of view.pkg.items) {
        let detail: Awaited<ReturnType<typeof getItem>> | null = null;
        try {
          detail = await getItem(entry.itemId);
        } catch {
          // Row gone entirely: read it as an already-deleted stay.
          stays.push({
            id: entry.itemId,
            title: entry.itemId,
            reason: "deleted",
            exportedRevision: entry.revision,
            currentRevision: null,
          });
          continue;
        }
        const title =
          typeof detail.metadata === "object" &&
          detail.metadata !== null &&
          "title" in detail.metadata
            ? String((detail.metadata as { title: unknown }).title ?? entry.itemId)
            : entry.itemId;
        if (deletableIds.has(entry.itemId)) {
          candidates.push({ id: entry.itemId, title, revision: entry.revision });
          continue;
        }
        if (detail.deleted) {
          stays.push({
            id: entry.itemId,
            title,
            reason: "deleted",
            exportedRevision: entry.revision,
            currentRevision: null,
          });
        } else if (detail.revision !== entry.revision) {
          stays.push({
            id: entry.itemId,
            title,
            reason: "changed",
            exportedRevision: entry.revision,
            currentRevision: detail.revision,
          });
        } else {
          stays.push({
            id: entry.itemId,
            title,
            reason: "consent",
            exportedRevision: entry.revision,
            currentRevision: detail.revision,
          });
        }
      }
      // Items deleted from disk entirely (no tombstone row) read as stays.
      view.candidates = candidates;
      view.stays = stays;
      view.itemsGone = isPackageItemsGone(candidates.length, stays);
      view.detailLoaded = true;
      packages = [...packages];
    } catch (error) {
      view.detailError = failureMessage(error);
      packages = [...packages];
    }
  }

  function stayReason(row: StayRow): string {
    if (row.reason === "deleted") return s.alreadyDeleted;
    if (row.reason === "changed")
      return `${s.changedAfterExport} (rev ${row.exportedRevision} → ${row.currentRevision})`;
    return s.consentLost;
  }

  async function confirm(view: PackageView): Promise<void> {
    if (view.confirmBusy) return;
    view.confirmBusy = true;
    view.confirmError = null;
    view.mismatch = false;
    try {
      if (!isReceiptCodeValid(view.code)) {
        view.confirmError = s.receiptInvalid;
        return;
      }
      const record = await confirmReceipt(view.pkg.id, normalizeReceiptCode(view.code));
      view.pkg = { ...view.pkg, confirmedAt: record.confirmedAt };
      packages = [...packages];
      await loadDetail(view);
    } catch (error) {
      const raw = error instanceof Error ? error.message : String(error ?? "");
      if (raw.includes("does not match")) {
        // Partial import: delete nothing in bulk, keep every manual path.
        view.mismatch = true;
      } else {
        view.confirmError = failureMessage(error);
      }
    } finally {
      view.confirmBusy = false;
      packages = [...packages];
    }
  }

  async function runBulkDelete(view: PackageView): Promise<void> {
    if (view.bulkBusy) return;
    if (!view.bulkArmed) {
      view.bulkArmed = true;
      packages = [...packages];
      return;
    }
    view.bulkBusy = true;
    const pkgCreatedAt = view.pkg.createdAt;
    const fallbackCount = view.candidates.length;
    try {
      const deletedIds = await bulkDelete(view.pkg.id);
      const deletedCount = deletedIds.length > 0 ? deletedIds.length : fallbackCount;
      // Persistent batch notice (survives navigation + restart).
      await setSetting(
        bulkNoticeKey(batchId),
        buildBulkNotice(deletedCount, pkgCreatedAt),
      ).catch(() => {});
      view.bulkDone = true;
      packagesNote = s.bulkDeleted;
      await load();
    } catch (error) {
      view.detailError = failureMessage(error);
      view.bulkArmed = false;
    } finally {
      view.bulkBusy = false;
      packages = [...packages];
    }
  }

  async function runDeletePackage(view: PackageView): Promise<void> {
    if (view.deleteBusy) return;
    if (!view.deleteArmed) {
      view.deleteArmed = true;
      packages = [...packages];
      return;
    }
    view.deleteBusy = true;
    try {
      await deleteExport(view.pkg.id);
      packagesNote = s.packageDeleted;
      await load();
    } catch (error) {
      view.detailError = failureMessage(error);
      view.deleteArmed = false;
    } finally {
      view.deleteBusy = false;
      packages = [...packages];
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
      await load();
    } catch (error) {
      buildError = failureMessage(error);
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
      shareError = failureMessage(error);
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
      shareError = failureMessage(error);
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
    <p>{exportSummaryLine(p, lang)}</p>
    <h3>{s.exportToExport} ({p.toExport.length})</h3>
    {#if p.toExport.length === 0}
      <p>{s.exportNoContent}</p>
    {:else}
      <ul>
        {#each p.toExport as item (item.id)}
          <li>
            {itemTypeLabel(item.itemType, lang)} · {item.title} · {s.revisionLabel}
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
          <li>{itemTypeLabel(item.itemType, lang)} · {item.title} · {item.reason}</li>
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

    <h3>{s.packagesTitle} ({packages.length})</h3>
    {#if packagesNote}
      <p>{packagesNote}</p>
    {/if}
    {#if packages.length === 0}
      <p>{s.noPackages}</p>
    {:else}
      <ul class="packages">
        {#each packages as view (view.pkg.id)}
          <li>
            <p class="pkg-name">{exportFileName(view.pkg.zipRelPath)}</p>
            <p>
              {s.packageDate}: {formatItemDate(view.pkg.createdAt)} ·
              {s.exportFingerprint}: {formatFingerprint(view.pkg.fingerprint)} ·
              {s.exportSize}: {formatSpace(view.pkg.sizeBytes)} ·
              {s.exportReceipt}: {formatFingerprint(view.pkg.expectedReceipt)} ·
              {view.pkg.confirmedAt !== null ? s.packageConfirmed : s.packageUnconfirmed}
            </p>
            {#if view.detailLoaded && view.itemsGone}
              <p>{s.itemsGone}</p>
            {:else if view.pkg.confirmedAt === null}
              <label>
                {s.receiptPrompt}
                <input
                  type="text"
                  bind:value={view.code}
                  placeholder={s.receiptPlaceholder}
                  maxlength={8}
                  inputmode="text"
                  autocomplete="off"
                  disabled={view.confirmBusy}
                />
              </label>
              <div class="buttons">
                <button onclick={() => void confirm(view)} disabled={view.confirmBusy}>
                  {s.confirmReceipt}
                </button>
              </div>
              {#if view.mismatch}
                <p class="error" role="alert">{s.receiptMismatch}</p>
              {/if}
              {#if view.confirmError}
                <p class="error" role="alert">{view.confirmError}</p>
              {/if}
            {:else}
              <p>{s.receiptConfirmedNote}</p>
              {#if view.detailError}
                <p class="error" role="alert">{view.detailError}</p>
              {:else if !view.detailLoaded}
                <p>{s.loading}</p>
              {:else if view.itemsGone}
                <p>{s.itemsGone}</p>
              {:else}
                <h4>{s.bulkDelete}</h4>
                {#if view.candidates.length === 0}
                  <p>{s.bulkNothing}</p>
                {:else if !view.bulkArmed}
                  <p>{s.confirmBulkQ}</p>
                  <p>{s.bulkWillDelete}:</p>
                  <ul>
                    {#each view.candidates as candidate (candidate.id)}
                      <li>
                        {candidate.title} · {s.revisionLabel}
                        {candidate.revision}
                      </li>
                    {/each}
                  </ul>
                {:else}
                  <p>{formatBulkConfirm(view.candidates.length, p.batchName, lang)}</p>
                  <ul>
                    {#each view.candidates as candidate (candidate.id)}
                      <li>
                        {candidate.title} · {s.revisionLabel}
                        {candidate.revision}
                      </li>
                    {/each}
                  </ul>
                {/if}
                {#if view.stays.length > 0}
                  <p>{s.bulkStays}:</p>
                  <ul>
                    {#each view.stays as stay (stay.id)}
                      <li>{stay.title} · {stayReason(stay)}</li>
                    {/each}
                  </ul>
                {/if}
                {#if view.candidates.length > 0}
                  <div class="buttons">
                    <button
                      onclick={() => void runBulkDelete(view)}
                      disabled={view.bulkBusy}
                    >
                      {view.bulkArmed ? s.bulkDeleteArmed : s.bulkDelete}
                    </button>
                    {#if view.bulkArmed}
                      <button
                        type="button"
                        onclick={() => {
                          view.bulkArmed = false;
                          packages = [...packages];
                        }}
                        disabled={view.bulkBusy}>{s.cancel}</button
                      >
                    {/if}
                  </div>
                {/if}
                {#if view.bulkDone}
                  <p>{s.bulkDeleted}</p>
                {/if}
              {/if}
            {/if}
            <div class="buttons">
              <button onclick={() => void runDeletePackage(view)} disabled={view.deleteBusy}>
                {view.deleteArmed ? s.deletePackageArmed : s.deletePackage}
              </button>
              {#if view.deleteArmed}
                <button
                  type="button"
                  onclick={() => {
                    view.deleteArmed = false;
                    packages = [...packages];
                  }}
                  disabled={view.deleteBusy}>{s.cancel}</button
                >
              {/if}
            </div>
            {#if view.deleteArmed && !view.pkg.confirmedAt}
              <p class="hint">{s.confirmPackageQ}</p>
            {/if}
          </li>
        {/each}
      </ul>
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

  h4 {
    font-size: 0.95rem;
    margin: 0.75rem 0 0;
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

  label {
    display: flex;
    flex-direction: column;
    gap: 0.25rem;
    margin-top: 0.5rem;
  }

  input {
    padding: 0.5rem;
    font-size: 1rem;
    font-family: monospace;
  }

  .error {
    color: #ff7a7a;
  }

  .hint {
    font-size: 0.85rem;
    color: #555;
  }

  ul {
    margin: 0.5rem 0;
    padding-left: 1.25rem;
  }

  li {
    margin-bottom: 0.25rem;
  }

  .packages {
    list-style: none;
    padding-left: 0;
  }

  .packages > li {
    border-top: 1px solid #ccc;
    padding-top: 0.5rem;
  }

  .pkg-name {
    font-family: monospace;
    overflow-wrap: anywhere;
  }
</style>
