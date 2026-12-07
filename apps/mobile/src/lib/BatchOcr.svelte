<!-- T49 S7 batch OCR: «Reconocer texto del lote» (good model "ocr").
  T51 S6/S7: runs on the shared singleton queue (`sharedOcrQueue`),
  so the batch and the automatic background runs never overlap (one
  native `recognize_text` at a time). Per-run progress rides on
  `runSharedOcrQueue`; a concurrent auto target merged into the run
  still recognizes with its own source rule but stays out of the
  batch summary counts.

  Collects document pages (target = page id, current image edited ??
  original via `resolveOcrSourcePath`, same as OcrPanel) and photos
  (target = item id), then runs them sequentially (batch skips any
  saved text, per-item failures don't stop the queue, dedupes,
  resumable because done ones have text). Shows progress «n de m» +
  Cancel, then a summary (recognized / skipped / failed). Disabled
  without the OCR model. -->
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
    /** Injectables for tests; defaults hit the native bridge. */
    listItemsFn?: (batchId: string) => Promise<ItemSummary[]>;
    getItemFn?: (itemId: string) => Promise<ItemDetail>;
    modelsFn?: () => Promise<ModelInfo[]>;
  }

  let {
    batchId,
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
  } | null>(null);
  let error = $state<string | null>(null);
  let queueRef = $state<OcrQueue | null>(null);
  let seenBatch = $state("");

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
        summary = { recognized: [], skipped: [], failed: preFailed };
        return;
      }
      // T51 S6/S7 shared singleton: batch and auto serialize here, so
      // the batch waits while an automatic run owns the queue (and
      // vice versa) instead of overlapping native recognitions.
      sharedOcrQueue.enqueueAll(targets);
      queueRef = sharedOcrQueue;
      const wanted = new Set(targets.map((target) => target.targetId));
      const result = await runSharedOcrQueue((p) => {
        done = p.done;
        total = p.total;
        failedCount = p.failed;
      });
      // A concurrent auto target merged into this run keeps its own
      // source rule, but only batch targets count in the summary.
      summary = {
        recognized: result.recognized.filter((id) => wanted.has(id)),
        skipped: result.skipped.filter((id) => wanted.has(id)),
        failed: [
          ...preFailed,
          ...result.failed.filter((failure) => wanted.has(failure.targetId)),
        ],
      };
      done = result.done;
      total = result.total;
      failedCount = summary.failed.length;
    } catch (failure) {
      error = message(failure);
    } finally {
      working = false;
      queueRef = null;
      // Leftovers (auto targets enqueued mid-batch, or the remainder
      // after a Cancel) still sit in the shared queue: kick the
      // background drain so they don't wait for the next trigger.
      kickSharedOcrDrain();
    }
  }

  function cancelBatch(): void {
    queueRef?.cancel();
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
    <p class="meta" role="note">{s.ocrModelMissing}</p>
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
    {#if summary.recognized.length === 0 && summary.skipped.length === 0 && summary.failed.length === 0}
      <p class="meta" role="status">{s.batchOcrEmpty}</p>
    {:else}
      <p class="meta" role="status">
        {s.batchOcrRecognized}: {summary.recognized.length} ·
        {s.batchOcrSkipped}: {summary.skipped.length} ·
        {s.batchOcrFailed}: {summary.failed.length}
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
