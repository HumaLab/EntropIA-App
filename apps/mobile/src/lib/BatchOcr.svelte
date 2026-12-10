<!-- T49 S7 batch OCR: «Reconocer texto del lote» (good model "ocr").
  T51 S6/S7: runs on the shared singleton queue (`sharedOcrQueue`),
  so the batch and the automatic background runs never overlap (one
  native `recognize_text` at a time). W1 S7: the batch accumulates its
  own targets via queue subscription, so it counts them even when an
  automatic drain run processes them without the batch progress
  listener; progress shows across runs. A concurrent auto target
  merged into the run still recognizes with its own source rule but
  stays out of the batch summary counts.

  Collects document pages (target = page id, current image edited ??
  original via `resolveOcrSourcePath`, same as OcrPanel) and photos
  (target = item id), then runs them sequentially (batch skips only
  good-model text and upgrades fast text, per-item failures don't stop
  the queue, dedupes keeping the latest image, resumable because done
  ones have good-model text). Shows progress «n de m» + Cancel, then a
  summary (recognized / skipped / failed). Disabled without the OCR
  model. -->
<script lang="ts">
  import { currentStrings, getLang } from "./i18n";
  import { friendlyBackendError } from "./errors";
  import Icon from "./ui/Icon.svelte";
  import {
    getItem,
    listItems,
    type ItemDetail,
    type ItemSummary,
  } from "./store";
  import { listModels, type ModelInfo } from "./models";
  import { isOcrInstalled } from "./models-download";
  import { resolveOcrSourcePath } from "./ocr";
  import { kickSharedOcrDrain } from "./ocr-auto";
  import {
    runSharedOcrQueue,
    sharedOcrQueue,
    type OcrQueue,
    type OcrQueueFailure,
    type OcrQueueTarget,
  } from "./ocr-queue";

  interface Props {
    batchId: string;
    /** Where «Gestionar modelos» leads (App passes a handler that
        remembers the return route; the href is the fallback). */
    modelsHref?: string;
    onManageModels?: (() => void) | null;
    /** Injectables for tests; defaults hit the native bridge. */
    listItemsFn?: (batchId: string) => Promise<ItemSummary[]>;
    getItemFn?: (itemId: string) => Promise<ItemDetail>;
    modelsFn?: () => Promise<ModelInfo[]>;
  }

  let {
    batchId,
    modelsHref = "#/ajustes",
    onManageModels = null,
    listItemsFn = listItems,
    getItemFn = getItem,
    modelsFn = listModels,
  }: Props = $props();
  const s = currentStrings();

  let installed = $state(false);
  let probing = $state(true);
  let working = $state(false);
  let done = $state(0);
  let total = $state(0);
  let failedCount = $state(0);
  let summary = $state<{
    recognized: string[];
    skipped: string[];
    failed: OcrQueueFailure[];
    cancelled: string[];
  } | null>(null);
  let error = $state<string | null>(null);
  let queueRef = $state<OcrQueue | null>(null);
  let seenBatch = $state("");
  // W-a S6/S7: Cancel targets only our own batch ids; the flag lets the
  // wait loop below exit promptly after the current item finishes.
  let cancelRequested = $state(false);
  let wantedIds = $state<string[]>([]);

  function message(failure: unknown): string {
    return friendlyBackendError(failure, getLang());
  }

  async function probeModels(): Promise<void> {
    probing = true;
    try {
      const entries = await modelsFn().catch(() => [] as ModelInfo[]);
      installed = isOcrInstalled(entries);
    } catch {
      installed = false;
    } finally {
      probing = false;
    }
  }

  $effect(() => {
    void batchId;
    // New batch: reset the run state and re-probe the model.
    if (seenBatch !== batchId) {
      seenBatch = batchId;
      summary = null;
      error = null;
      done = 0;
      total = 0;
      failedCount = 0;
      cancelRequested = false;
      wantedIds = [];
      void probeModels();
    }
  });

  function collectTargets(details: ItemDetail[]): {
    targets: OcrQueueTarget[];
    earlyFailed: OcrQueueFailure[];
  } {
    const targets: OcrQueueTarget[] = [];
    const earlyFailed: OcrQueueFailure[] = [];
    for (const detail of details) {
      try {
        if (detail.itemType === "document") {
          for (const page of detail.pages) {
            const src = resolveOcrSourcePath(page.files);
            if (src == null) continue;
            targets.push({
              targetId: page.pageId,
              imagePath: src,
              kind: "page",
              model: "ocr",
              source: "batch",
            });
          }
        } else if (detail.itemType === "photo") {
          const src = resolveOcrSourcePath(detail.files);
          if (src == null) continue;
          targets.push({
            targetId: detail.id,
            imagePath: src,
            kind: "photo",
            model: "ocr",
            source: "batch",
          });
        }
        // Interviews carry no image: ignored.
      } catch (failure) {
        earlyFailed.push({ targetId: detail.id, error: failure });
      }
    }
    return { targets, earlyFailed };
  }

  async function startBatch(): Promise<void> {
    if (working || !installed) return;
    working = true;
    error = null;
    summary = null;
    done = 0;
    total = 0;
    failedCount = 0;
    cancelRequested = false;
    wantedIds = [];
    let unsub: (() => void) | null = null;
    try {
      const rows = await listItemsFn(batchId);
      const details: ItemDetail[] = [];
      const earlyFailed: OcrQueueFailure[] = [];
      for (const row of rows) {
        try {
          details.push(await getItemFn(row.id));
        } catch (failure) {
          earlyFailed.push({ targetId: row.id, error: failure });
        }
      }
      const collected = collectTargets(details);
      const targets = collected.targets;
      const preFailed = [...earlyFailed, ...collected.earlyFailed];
      if (targets.length === 0) {
        summary = { recognized: [], skipped: [], failed: preFailed, cancelled: [] };
        return;
      }
      // W1 S7: accumulate our own targets via subscription, so a batch
      // started while an auto drain owns the queue still counts the
      // targets the drain processes without our progress listener.
      // W-a S6/S7: cancelled events count too, so Cancel exits promptly
      // with a summary instead of hanging on ids that never emit
      // recognized/skipped/failed.
      const wanted = new Set(targets.map((target) => target.targetId));
      const recognizedAcc = new Set<string>();
      const skippedAcc = new Set<string>();
      const failedAcc = new Map<string, unknown>();
      const cancelledAcc = new Set<string>();
      const isAccounted = (id: string): boolean =>
        recognizedAcc.has(id) || skippedAcc.has(id) || failedAcc.has(id) || cancelledAcc.has(id);
      const refresh = (): void => {
        done = recognizedAcc.size + skippedAcc.size + failedAcc.size + cancelledAcc.size;
        total = wanted.size;
        failedCount = failedAcc.size + preFailed.length;
      };
      refresh();
      unsub = sharedOcrQueue.subscribe((event) => {
        if (!wanted.has(event.targetId)) return;
        if (isAccounted(event.targetId)) return;
        if (event.kind === "recognized") recognizedAcc.add(event.targetId);
        else if (event.kind === "skipped") skippedAcc.add(event.targetId);
        else if (event.kind === "cancelled") cancelledAcc.add(event.targetId);
        else failedAcc.set(event.targetId, event.error);
        refresh();
      });
      // T51 S6/S7 shared singleton: batch and auto serialize here, so
      // the batch waits while an automatic run owns the queue (and
      // vice versa) instead of overlapping native recognitions.
      sharedOcrQueue.enqueueAll(targets);
      queueRef = sharedOcrQueue;
      wantedIds = [...wanted];
      cancelRequested = false;
      // Drive the shared queue until every wanted id is accounted
      // (recognized/skipped/failed/cancelled). Concurrent auto targets
      // merged into these runs keep their own source rule via
      // subscription filtering above. Cancel removes only our pending
      // targets, so an auto drain keeps its own work; leftovers count
      // as cancelled below and the loop exits after the current item.
      while (
        recognizedAcc.size + skippedAcc.size + failedAcc.size + cancelledAcc.size <
          wanted.size &&
        !cancelRequested
      ) {
        const result = await runSharedOcrQueue();
        for (const id of result.cancelledIds ?? []) {
          if (wanted.has(id) && !isAccounted(id)) cancelledAcc.add(id);
        }
        refresh();
        if (cancelRequested) break;
        if (sharedOcrQueue.size === 0 && !sharedOcrQueue.isRunning) break;
      }
      if (cancelRequested) {
        for (const id of wanted) {
          if (!isAccounted(id)) cancelledAcc.add(id);
        }
        refresh();
      }
      // A concurrent auto target merged into this run keeps its own
      // source rule, but only batch targets count in the summary
      // (subscription already filtered by `wanted`).
      summary = {
        recognized: [...recognizedAcc].filter((id) => wanted.has(id)),
        skipped: [...skippedAcc].filter((id) => wanted.has(id)),
        failed: [
          ...preFailed,
          ...[...failedAcc.entries()]
            .filter(([id]) => wanted.has(id))
            .map(([targetId, error]) => ({ targetId, error })),
        ],
        cancelled: [...cancelledAcc].filter((id) => wanted.has(id)),
      };
      done =
        recognizedAcc.size + skippedAcc.size + failedAcc.size + cancelledAcc.size;
      total = wanted.size;
      failedCount = summary.failed.length;
    } catch (failure) {
      error = message(failure);
    } finally {
      unsub?.();
      working = false;
      queueRef = null;
      // Leftovers (auto targets enqueued mid-batch) still sit in the
      // shared queue: kick the background drain so they don't wait for
      // the next trigger. Cancelled batch targets were already removed. 
      kickSharedOcrDrain();
    }
  }

  function cancelBatch(): void {
    // W-a S6/S7: cancel only our own batch targets; auto targets in the
    // shared queue keep running. The wait loop counts the remainder as
    // cancelled and exits after the current item finishes.
    cancelRequested = true;
    if (wantedIds.length > 0) queueRef?.cancel(wantedIds);
    else queueRef?.cancel();
  }
</script>

<div class="batch-ocr">
  <button
    type="button"
    class="btn btn-secondary batch-ocr-btn"
    onclick={() => void startBatch()}
    disabled={working || probing || !installed}
  >
    <Icon name="document" size={18} />{s.batchOcrAction}
  </button>
  {#if !probing && !installed}
    <div class="banner banner-warning" role="note">
      <Icon name="warning" size={18} /><span>{s.ocrModelMissing}</span>
    </div>
    {#if onManageModels}
      <button type="button" class="btn btn-ghost block" onclick={onManageModels}>
        {s.modelsManage}
      </button>
    {:else}
      <a class="btn btn-ghost block" href={modelsHref}>{s.modelsManage}</a>
    {/if}
  {/if}
  {#if working}
    <p class="loading" role="status">
      {s.recognizingText} {done} {s.batchOcrOf} {total}
    </p>
    <div class="row-actions">
      <button type="button" class="btn btn-ghost" onclick={cancelBatch}>
        {s.cancel}
      </button>
    </div>
  {/if}
  {#if summary && !working}
    {#if summary.recognized.length === 0 && summary.skipped.length === 0 && summary.failed.length === 0 && summary.cancelled.length === 0}
      <p class="meta" role="status">{s.batchOcrEmpty}</p>
    {:else}
      <p class="meta" role="status">
        {s.batchOcrRecognized}: {summary.recognized.length} ·
        {s.batchOcrSkipped}: {summary.skipped.length} ·
        {s.batchOcrFailed}: {summary.failed.length} ·
        {s.cancel}: {summary.cancelled.length}
      </p>
      {#if summary.failed.length > 0}
        <ul class="batch-ocr-failures">
          {#each summary.failed as failure (failure.targetId)}
            <li>{message(failure.error)}</li>
          {/each}
        </ul>
      {/if}
    {/if}
  {/if}
  {#if error}
    <div class="banner banner-danger" role="alert">
      <Icon name="warning" size={18} /><span>{error}</span>
    </div>
  {/if}
</div>

<style>
  .batch-ocr {
    display: flex;
    flex-direction: column;
    gap: var(--sp-2);
  }

  .batch-ocr-btn {
    width: 100%;
  }

  .batch-ocr-failures {
    margin: 0;
    padding-left: var(--sp-4);
    font-size: var(--fs-sm);
    color: var(--secondary);
  }
</style>
