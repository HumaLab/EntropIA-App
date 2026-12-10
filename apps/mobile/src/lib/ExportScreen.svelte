<script lang="ts">
  import { onMount } from "svelte";
  import { listen } from "@tauri-apps/api/event";
  import { formatSpace } from "./batches";
  import { currentStrings, getLang, lang } from "./i18n";
  import { friendlyBackendError } from "./errors";
  import Icon from "./ui/Icon.svelte";
  import {
    buildBulkNotice,
    buildExportPackage,
    buildPcPackage,
    bulkNoticeKey,
    canBuildPackage,
    exportFileName,
    exportSummaryLine,
    fetchExportPlan,
    formatBulkConfirm,
    formatFingerprint,
    formatUnreviewedNotice,
    isDoneStale,
    isExportShareName,
    isPackageItemsGone,
    isReceiptCodeValid,
    normalizeReceiptCode,
    progressPercent,
    type ExportDone,
    type ExportPackage,
    type ExportPlan,
    type PcExportDone,
  } from "./export";
  import { exportContentKey, isPcCardStale, packageCardView, runCardAction } from "./export-cards";
  import { formatItemDate, itemTypeLabel } from "./items";
  import {
    bulkDelete,
    bulkDeleteCandidates,
    confirmReceipt,
    deleteExport,
    getItem,
    listExports,
    setSetting,
    unconfirmReceipt,
  } from "./store";
  import { saveExport, shareExport } from "./capture";

  const s = currentStrings();

  let { batchId }: { batchId: string } = $props();

  let plan = $state<ExportPlan | null>(null);
  let loading = $state(true);
  let loadError = $state<string | null>(null);
  let building = $state<null | "pc" | "package">(null);
  let buildError = $state<string | null>(null);
  let pcError = $state<string | null>(null);
  let done = $state<ExportDone | null>(null);
  let pcDone = $state<PcExportDone | null>(null);
  let progress = $state({ current: 0, total: 1 });
  let pkgBusy = $state(false);
  let pcBusy = $state(false);
  let pcPlanKey = $state<string | null>(null);
  let shareError = $state<string | null>(null);
  let pcShareError = $state<string | null>(null);
  let savedNote = $state<string | null>(null);
  let pcSavedNote = $state<string | null>(null);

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
    unconfirmArmed: boolean;
    unconfirmBusy: boolean;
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
      if (pcDone && isPcCardStale(pcPlanKey, freshPlan)) {
        // The batch moved on since the «para la PC» zip was built
        // (items added, removed or bumped): hide the card instead of
        // sharing a zip that no longer matches the batch.
        pcDone = null;
        pcSavedNote = null;
        pcShareError = null;
        pcPlanKey = null;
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
        unconfirmArmed: false,
        unconfirmBusy: false,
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

  // T28 S7 «Anular confirmación»: one-tap arm like the other danger
  // actions, then back to «Sin confirmar» so «Borrar lo que viajó» is
  // no longer offered. Never deletes anything.
  async function runUnconfirm(view: PackageView): Promise<void> {
    if (view.unconfirmBusy) return;
    if (!view.unconfirmArmed) {
      view.unconfirmArmed = true;
      packages = [...packages];
      return;
    }
    view.unconfirmBusy = true;
    try {
      const record = await unconfirmReceipt(view.pkg.id);
      view.pkg = { ...view.pkg, confirmedAt: record.confirmedAt };
      view.unconfirmArmed = false;
      packages = [...packages];
      await loadDetail(view);
    } catch (error) {
      view.detailError = failureMessage(error);
      view.unconfirmArmed = false;
    } finally {
      view.unconfirmBusy = false;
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
    building = "package";
    buildError = null;
    done = null;
    progress = { current: 0, total: 1 };
    try {
      done = await buildExportPackage(batchId);
      await load();
    } catch (error) {
      buildError = failureMessage(error);
    } finally {
      building = null;
    }
  }

  async function buildPc(): Promise<void> {
    if (building) return;
    building = "pc";
    pcError = null;
    pcDone = null;
    pcPlanKey = null;
    progress = { current: 0, total: 1 };
    try {
      pcDone = await buildPcPackage(batchId, getLang());
      pcPlanKey = plan ? exportContentKey(plan) : null;
    } catch (error) {
      pcError = failureMessage(error);
    } finally {
      building = null;
    }
  }

  async function share(): Promise<void> {
    const target = done;
    if (!target) return;
    try {
      await runCardAction(
        () => pkgBusy,
        (busy) => {
          pkgBusy = busy;
        },
        async () => {
          shareError = null;
          savedNote = null;
          const name = exportFileName(target.zipRelPath);
          if (!isExportShareName(name)) throw new Error("bad file name");
          await shareExport(name);
        },
      );
    } catch (error) {
      shareError = failureMessage(error);
    }
  }

  async function save(): Promise<void> {
    const target = done;
    if (!target) return;
    try {
      await runCardAction(
        () => pkgBusy,
        (busy) => {
          pkgBusy = busy;
        },
        async () => {
          shareError = null;
          savedNote = null;
          const name = exportFileName(target.zipRelPath);
          if (!isExportShareName(name)) throw new Error("bad file name");
          await saveExport(name);
          savedNote = s.exportSaved;
        },
      );
    } catch (error) {
      shareError = failureMessage(error);
    }
  }

  async function sharePc(): Promise<void> {
    const target = pcDone;
    if (!target) return;
    try {
      await runCardAction(
        () => pcBusy,
        (busy) => {
          pcBusy = busy;
        },
        async () => {
          pcShareError = null;
          pcSavedNote = null;
          const name = exportFileName(target.zipRelPath);
          if (!isExportShareName(name)) throw new Error("bad file name");
          await shareExport(name);
        },
      );
    } catch (error) {
      pcShareError = failureMessage(error);
    }
  }

  async function savePc(): Promise<void> {
    const target = pcDone;
    if (!target) return;
    try {
      await runCardAction(
        () => pcBusy,
        (busy) => {
          pcBusy = busy;
        },
        async () => {
          pcShareError = null;
          pcSavedNote = null;
          const name = exportFileName(target.zipRelPath);
          if (!isExportShareName(name)) throw new Error("bad file name");
          await saveExport(name);
          pcSavedNote = s.exportPcSaved;
        },
      );
    } catch (error) {
      pcShareError = failureMessage(error);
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

<div class="exp">
  {#if loading}
    <p class="loading" role="status">{s.loading}</p>
    <div class="skeleton" aria-hidden="true"></div>
  {:else if loadError || !plan}
    <div class="banner banner-danger" role="alert">
      <Icon name="warning" size={18} /><span>{loadError ?? s.loadError}</span>
    </div>
    <button type="button" class="btn btn-ghost" onclick={() => void load()}>{s.retry}</button>
  {:else}
    {@const p = plan}
    <h2 class="eyebrow">{s.exportStep1}</h2>
    <section class="card" aria-label={s.exportTitle}>
      <h3 class="eyebrow">{s.exportTitle}</h3>
      <p class="summary">{exportSummaryLine(p, lang)}</p>
      {#if p.unreviewedCount > 0}
        <div class="banner banner-warning" role="status">
          <Icon name="warning" size={18} /><span>{formatUnreviewedNotice(p.unreviewedCount, lang)}</span>
        </div>
      {/if}
      <dl class="facts">
        <div>
          <dt>{s.exportToExport}</dt>
          <dd>{p.toExport.length}</dd>
        </div>
        <div>
          <dt>{s.exportTotalSize}</dt>
          <dd>{formatSpace(p.totalBytes)}</dd>
        </div>
        <div>
          <dt>{s.exportFreeSpace}</dt>
          <dd>{formatSpace(p.freeBytes)}</dd>
        </div>
      </dl>
      {#if p.toExport.length === 0}
        <p class="empty">{s.exportNoContent}</p>
      {:else}
        <ul class="list">
          {#each p.toExport as item (item.id)}
            <li class="line">
              <span class="row-text">
                <strong>{itemTypeLabel(item.itemType, lang)} · {item.title}</strong>
                <small>{s.revisionLabel} {item.revision} · {formatSpace(item.bytes)}</small>
              </span>
            </li>
          {/each}
        </ul>
      {/if}
    </section>

    <section class="card" aria-label={s.exportExcluded}>
      <h3 class="eyebrow">{s.exportExcluded} ({p.excluded.length})</h3>
      {#if p.excluded.length === 0}
        <div class="banner banner-success" role="status">
          <Icon name="check" size={18} /><span>{s.exportEmptyExcluded}</span>
        </div>
      {:else}
        <ul class="list">
          {#each p.excluded as item (item.id)}
            <li class="line">
              <span class="row-text">
                <strong>{itemTypeLabel(item.itemType, lang)} · {item.title}</strong>
                <small>{item.reason}</small>
              </span>
            </li>
          {/each}
        </ul>
      {/if}
    </section>

    <h2 class="eyebrow">{s.exportStep2}</h2>
    <section class="card choice choice-primary" aria-label={s.exportPcChoice}>
      <h3 class="eyebrow">{s.exportPcChoice}</h3>
      <p class="hint">{s.exportPcHint}</p>
      <button
        type="button"
        class="btn btn-primary build-btn"
        onclick={() => void buildPc()}
        disabled={building !== null || !canBuildPackage(p)}
      >
        <Icon name="export" size={20} />{building === "pc" ? s.exportPcBuilding : s.exportPcBuild}
      </button>
      {#if building === "pc"}
        {@const pcPct = progressPercent(progress.current, progress.total)}
        <div
          class="meter"
          role="progressbar"
          aria-valuemin={0}
          aria-valuemax={100}
          aria-valuenow={pcPct}
          aria-label={s.exportPcBuilding}
        >
          <i style={`width: ${pcPct}%`}></i>
        </div>
        <p class="meta progress-line" aria-live="polite">{pcPct} %</p>
      {/if}
      {#if pcError}
        <div class="banner banner-danger" role="alert">
          <Icon name="warning" size={18} /><span>{pcError}</span>
        </div>
      {/if}
      {#if pcDone}
        {@const pcResult = pcDone}
        <section class="card result" aria-label={exportFileName(pcResult.zipRelPath)}>
          <p class="mono pkg-name">{exportFileName(pcResult.zipRelPath)}</p>
          <dl class="facts">
            <div>
              <dt>{s.exportSize}</dt>
              <dd>{formatSpace(pcResult.sizeBytes)}</dd>
            </div>
          </dl>
          <div class="share-row">
            <button
              type="button"
              class="btn btn-secondary"
              onclick={() => void sharePc()}
              disabled={pcBusy}
            >
              <Icon name="export" size={20} />{s.exportShare}
            </button>
            <button
              type="button"
              class="btn btn-ghost"
              onclick={() => void savePc()}
              disabled={pcBusy}
            >
              {s.exportSave}
            </button>
          </div>
          {#if pcShareError}
            <div class="banner banner-danger" role="alert">
              <Icon name="warning" size={18} /><span>{pcShareError}</span>
            </div>
          {/if}
          {#if pcSavedNote}
            <div class="banner banner-success" role="status">
              <Icon name="check" size={18} /><span>{pcSavedNote}</span>
            </div>
          {/if}
        </section>
      {/if}
    </section>

    <section class="card choice" aria-label={s.exportPackageChoice}>
      <h3 class="eyebrow">{s.exportPackageChoice}</h3>
      <p class="hint">{s.exportPackageHint}</p>
      <button
        type="button"
        class="btn btn-secondary build-btn"
        onclick={() => void build()}
        disabled={building !== null || !canBuildPackage(p)}
      >
        <Icon name="export" size={20} />{building === "package" ? s.exportGenerating : s.exportGenerate}
      </button>
      {#if building === "package"}
        {@const pct = progressPercent(progress.current, progress.total)}
        <div
          class="meter"
          role="progressbar"
          aria-valuemin={0}
          aria-valuemax={100}
          aria-valuenow={pct}
          aria-label={s.exportGenerating}
        >
          <i style={`width: ${pct}%`}></i>
        </div>
        <p class="meta progress-line" aria-live="polite">{pct} %</p>
      {/if}
      {#if buildError}
        <div class="banner banner-danger" role="alert">
          <Icon name="warning" size={18} /><span>{buildError}</span>
        </div>
      {/if}
      {#if done}
      {@const result = done}
      <section class="card result" aria-label={exportFileName(result.zipRelPath)}>
        <h3 class="eyebrow">{s.packagesTitle}</h3>
        <p class="mono pkg-name">{exportFileName(result.zipRelPath)}</p>
        <dl class="facts">
          <div>
            <dt>{s.exportFingerprint}</dt>
            <dd class="mono">{formatFingerprint(result.fingerprint)}</dd>
          </div>
          <div>
            <dt>{s.exportSize}</dt>
            <dd>{formatSpace(result.sizeBytes)}</dd>
          </div>
        </dl>
        <div class="share-row">
          <button
            type="button"
            class="btn btn-secondary"
            onclick={() => void share()}
            disabled={pkgBusy}
          >
            <Icon name="export" size={20} />{s.exportShare}
          </button>
          <button
            type="button"
            class="btn btn-ghost"
            onclick={() => void save()}
            disabled={pkgBusy}
          >
            {s.exportSave}
          </button>
        </div>
        {#if shareError}
          <div class="banner banner-danger" role="alert">
            <Icon name="warning" size={18} /><span>{shareError}</span>
          </div>
        {/if}
        {#if savedNote}
          <div class="banner banner-success" role="status">
            <Icon name="check" size={18} /><span>{savedNote}</span>
          </div>
        {/if}
      </section>
    {/if}
    </section>

    <h2 class="eyebrow">{s.exportStep3}</h2>
    <h3 class="eyebrow">{s.packagesTitle} ({packages.length})</h3>
    {#if packagesNote}
      <div class="banner banner-success" role="status">
        <Icon name="check" size={18} /><span>{packagesNote}</span>
      </div>
    {/if}
    {#if packages.length === 0}
      <p class="empty">{s.noPackages}</p>
    {:else}
      <ul class="pkg-list">
        {#each packages as view (view.pkg.id)}
          {@const card = packageCardView(view.pkg)}
          <li class="card pkg">
            <p class="mono pkg-name">{card.fileName}</p>
            <p class="meta">
              {s.packageDate}: {formatItemDate(card.createdAt)}
            </p>
            <dl class="facts">
              <div>
                <dt>{s.exportFingerprint}</dt>
                <dd class="mono">{formatFingerprint(card.fingerprint)}</dd>
              </div>
              <div>
                <dt>{s.exportSize}</dt>
                <dd>{formatSpace(card.sizeBytes)}</dd>
              </div>
            </dl>
            <p>
              <span class="chip" class:ok={view.pkg.confirmedAt !== null}>
                {#if view.pkg.confirmedAt !== null}<Icon name="check" size={12} />{/if}
                {view.pkg.confirmedAt !== null ? s.packageConfirmed : s.packageUnconfirmed}
              </span>
            </p>
            {#if view.detailLoaded && view.itemsGone}
              <div class="banner banner-info" role="status">
                <Icon name="info" size={18} /><span>{s.itemsGone}</span>
              </div>
            {:else if view.pkg.confirmedAt === null}
              <div class="field">
                <label class="field-label" for={`receipt-${view.pkg.id}`}>{s.receiptPrompt}</label>
                <input
                  id={`receipt-${view.pkg.id}`}
                  class="input-mono"
                  type="text"
                  bind:value={view.code}
                  placeholder={s.receiptPlaceholder}
                  maxlength={8}
                  inputmode="text"
                  autocomplete="off"
                  autocapitalize="none"
                  spellcheck={false}
                  disabled={view.confirmBusy}
                />
              </div>
              <button
                type="button"
                class="btn btn-secondary confirm-btn"
                onclick={() => void confirm(view)}
                disabled={view.confirmBusy}
              >
                <Icon name="check" size={20} />{s.confirmReceipt}
              </button>
              {#if view.mismatch}
                <div class="banner banner-danger" role="alert">
                  <Icon name="warning" size={18} /><span>{s.receiptMismatch}</span>
                </div>
              {/if}
              {#if view.confirmError}
                <div class="banner banner-danger" role="alert">
                  <Icon name="warning" size={18} /><span>{view.confirmError}</span>
                </div>
              {/if}
            {:else}
              <div class="banner banner-success" role="status">
                <Icon name="check" size={18} /><span>{s.receiptConfirmedNote}</span>
              </div>
              <div class="pkg-actions">
                <button
                  type="button"
                  class="btn {view.unconfirmArmed ? 'btn-danger' : 'btn-ghost'}"
                  onclick={() => void runUnconfirm(view)}
                  disabled={view.unconfirmBusy}
                >
                  <Icon name="back" size={20} />
                  {view.unconfirmArmed ? s.unconfirmReceiptArmed : s.unconfirmReceipt}
                </button>
                {#if view.unconfirmArmed}
                  <button
                    type="button"
                    class="icon-btn"
                    onclick={() => {
                      view.unconfirmArmed = false;
                      packages = [...packages];
                    }}
                    disabled={view.unconfirmBusy}
                    aria-label={s.cancel}
                  >
                    <Icon name="close" />
                  </button>
                {/if}
              </div>
              {#if view.detailError}
                <div class="banner banner-danger" role="alert">
                  <Icon name="warning" size={18} /><span>{view.detailError}</span>
                </div>
              {:else if !view.detailLoaded}
                <p class="loading" role="status">{s.loading}</p>
              {:else if view.itemsGone}
                <div class="banner banner-info" role="status">
                  <Icon name="info" size={18} /><span>{s.itemsGone}</span>
                </div>
              {:else}
                <h4 class="eyebrow">{s.bulkDelete}</h4>
                {#if view.candidates.length === 0}
                  <div class="banner banner-info" role="status">
                    <Icon name="info" size={18} /><span>{s.bulkNothing}</span>
                  </div>
                {:else if !view.bulkArmed}
                  <div class="banner banner-warning" role="note">
                    <Icon name="warning" size={18} />
                    <span>{s.confirmBulkQ} {s.bulkWillDelete}:</span>
                  </div>
                  <ul class="list">
                    {#each view.candidates as candidate (candidate.id)}
                      <li class="line">
                        <span class="row-text">
                          <strong>{candidate.title}</strong>
                          <small>{s.revisionLabel} {candidate.revision}</small>
                        </span>
                      </li>
                    {/each}
                  </ul>
                {:else}
                  <div class="banner banner-warning" role="alert">
                    <Icon name="warning" size={18} />
                    <span>{formatBulkConfirm(view.candidates.length, p.batchName, lang)}</span>
                  </div>
                  <ul class="list">
                    {#each view.candidates as candidate (candidate.id)}
                      <li class="line">
                        <span class="row-text">
                          <strong>{candidate.title}</strong>
                          <small>{s.revisionLabel} {candidate.revision}</small>
                        </span>
                      </li>
                    {/each}
                  </ul>
                {/if}
                {#if view.stays.length > 0}
                  <p class="meta">{s.bulkStays}:</p>
                  <ul class="list">
                    {#each view.stays as stay (stay.id)}
                      <li class="line">
                        <span class="row-text">
                          <strong>{stay.title}</strong>
                          <small>{stayReason(stay)}</small>
                        </span>
                      </li>
                    {/each}
                  </ul>
                {/if}
                {#if view.candidates.length > 0}
                  <div class="pkg-actions">
                    <button
                      type="button"
                      class="btn {view.bulkArmed ? 'btn-danger' : 'btn-secondary'}"
                      onclick={() => void runBulkDelete(view)}
                      disabled={view.bulkBusy}
                    >
                      <Icon name="trash" size={20} />
                      {view.bulkArmed ? s.bulkDeleteArmed : s.bulkDelete}
                    </button>
                    {#if view.bulkArmed}
                      <button
                        type="button"
                        class="icon-btn"
                        onclick={() => {
                          view.bulkArmed = false;
                          packages = [...packages];
                        }}
                        disabled={view.bulkBusy}
                        aria-label={s.cancel}
                      >
                        <Icon name="close" />
                      </button>
                    {/if}
                  </div>
                {/if}
                {#if view.bulkDone}
                  <div class="banner banner-success" role="status">
                    <Icon name="check" size={18} /><span>{s.bulkDeleted}</span>
                  </div>
                {/if}
              {/if}
            {/if}
            <div class="pkg-actions">
              <button
                type="button"
                class="btn {view.deleteArmed ? 'btn-danger' : 'btn-ghost'}"
                onclick={() => void runDeletePackage(view)}
                disabled={view.deleteBusy}
              >
                <Icon name="trash" size={20} />
                {view.deleteArmed ? s.deletePackageArmed : s.deletePackage}
              </button>
              {#if view.deleteArmed}
                <button
                  type="button"
                  class="icon-btn"
                  onclick={() => {
                    view.deleteArmed = false;
                    packages = [...packages];
                  }}
                  disabled={view.deleteBusy}
                  aria-label={s.cancel}
                >
                  <Icon name="close" />
                </button>
              {/if}
            </div>
            {#if view.deleteArmed && !view.pkg.confirmedAt}
              <div class="banner banner-warning" role="note">
                <Icon name="warning" size={18} /><span>{s.confirmPackageQ}</span>
              </div>
            {/if}
          </li>
        {/each}
      </ul>
    {/if}
  {/if}
</div>

<style>
  .exp {
    display: flex;
    flex-direction: column;
    gap: var(--sp-3);
  }

  .summary {
    margin: 0;
    font-family: var(--serif);
    font-size: var(--fs-md);
  }

  .facts {
    margin: 0;
    padding: 0;
    display: grid;
    gap: var(--sp-1);
  }

  .facts > div {
    display: flex;
    align-items: baseline;
    justify-content: space-between;
    gap: var(--sp-3);
    padding: var(--sp-2) 0;
    border-top: 1px solid var(--hair);
  }

  .facts dt {
    color: var(--muted);
    font-size: var(--fs-sm);
    flex: none;
  }

  .facts dd {
    margin: 0;
    font-size: var(--fs-base);
    text-align: right;
    min-width: 0;
    overflow-wrap: anywhere;
  }

  .line {
    min-width: 0;
    padding: var(--sp-2) var(--sp-1);
  }

  .build-btn {
    width: 100%;
    min-height: 56px;
    font-size: var(--fs-md);
  }

  .hint {
    margin: 0;
    color: var(--muted);
    font-size: var(--fs-sm);
  }

  .progress-line {
    text-align: center;
    font-variant-numeric: tabular-nums;
  }

  .result .share-row {
    display: grid;
    gap: var(--sp-2);
  }

  .pkg-list {
    list-style: none;
    margin: 0;
    padding: 0;
    display: grid;
    gap: var(--sp-3);
  }

  .pkg-name {
    overflow-wrap: anywhere;
  }

  .confirm-btn {
    width: 100%;
  }

  .pkg-actions {
    display: flex;
    align-items: center;
    gap: var(--sp-2);
    flex-wrap: wrap;
  }

  .pkg-actions .btn {
    flex: 1;
    min-width: min(12rem, 100%);
  }
</style>
