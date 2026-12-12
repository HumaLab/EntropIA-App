<!-- T6 S2/S6 interview transcription panel.

  On-demand «Transcribir» with optional «Separar hablantes», progress
  with cancel, and a viewer for the saved transcript. The job runs in
  the Android foreground service: leaving and re-entering the screen
  reattaches to the running job through `transcription_status`
  (polling is the contract — the plugin emits no progress events).
  Leaving never cancels; only «Cancelar» does. Everything injectable
  for tests; the screen owns only the mount point and the seek. -->
<script lang="ts">
  import { currentStrings, getLang } from "./i18n";
  import { friendlyBackendError } from "./errors";
  import Icon from "./ui/Icon.svelte";
  import { hashFor } from "./router";
  import {
    cancelTranscription,
    clearTranscriptTerminalSettled,
    getTranscriptionStatus,
    isTranscriptTerminalSettled,
    markTranscriptTerminalSettled,
    parseTranscriptionError,
    persistTranscript,
    startTranscription,
    type TranscriptionErrorCode,
    type TranscriptionResult,
    type TranscriptionStatus,
  } from "./transcription";
  import {
    clearTranscript,
    getTranscript,
    resolveFilePath,
    type StoredTranscript,
  } from "./store";
  import {
    needsReplaceConfirm,
    segmentAtTime,
    transcribeHint,
    transcriptionErrorMessage,
    transcriptionPhaseLabel,
    transcriptPlainText,
    transcriptViewerRows,
  } from "./transcript-view";

  interface Props {
    /** Interview item id: the transcript store key and job filter. */
    itemId: string;
    /** Audio file `relPath` (resolved to a device path only at start). */
    audioRelPath: string;
    /** Current player position (highlights the segment under it). */
    positionMs?: number;
    /** Tapping a segment seeks the interview player to that time. */
    onSeek: (ms: number) => void;
    /** Injectables for tests; defaults hit the native bridge. */
    startFn?: (
      itemId: string,
      audioPath: string,
      opts?: { diarize?: boolean },
    ) => Promise<unknown>;
    statusFn?: (itemId: string) => Promise<TranscriptionStatus>;
    cancelFn?: () => Promise<void>;
    persistFn?: (itemId: string, result: TranscriptionResult) => Promise<StoredTranscript>;
    getFn?: (itemId: string) => Promise<StoredTranscript | null>;
    clearFn?: (itemId: string) => Promise<void>;
    resolvePathFn?: (itemId: string, relPath: string) => Promise<string>;
  }

  let {
    itemId,
    audioRelPath,
    positionMs = 0,
    onSeek,
    startFn = startTranscription,
    statusFn = getTranscriptionStatus,
    cancelFn = cancelTranscription,
    persistFn = persistTranscript,
    getFn = getTranscript,
    clearFn = clearTranscript,
    resolvePathFn = resolveFilePath,
  }: Props = $props();
  const s = currentStrings();

  let loading = $state(true);
  let saved = $state<StoredTranscript | null>(null);
  let running = $state(false);
  let progress = $state(0);
  let phase = $state<TranscriptionStatus["phase"]>(null);
  let busy = $state(false);
  let diarize = $state(false);
  const diarizeId = $derived(`tx-diarize-${itemId}`);
  let errorCode = $state<TranscriptionErrorCode | null>(null);
  let missingIds = $state<string[]>([]);
  let loadError = $state<string | null>(null);
  let emptyNotice = $state(false);
  let copied = $state(false);
  let replaceArmed = $state(false);
  let deleteArmed = $state(false);
  let searchQuery = $state("");
  const SPEAKER_COLORS = ["var(--accent-hover)", "var(--success)", "var(--warning)", "var(--info)"];
  function speakerColor(label: string): string {
    let hash = 0;
    for (let i = 0; i < label.length; i += 1) hash = (hash * 31 + label.charCodeAt(i)) | 0;
    return SPEAKER_COLORS[Math.abs(hash) % SPEAKER_COLORS.length];
  }
  let copyEl: HTMLTextAreaElement | null = $state(null);
  let pollTimer = $state<number | null>(null);
  /** Latest interview the load ran for (plain: never retriggers the effect). */
  let seenId: string | null = null;

  const hint = $derived(transcribeHint(diarize, getLang()));
  const rows = $derived(
    saved ? transcriptViewerRows(saved.segments, saved.diarized, getLang()) : [],
  );
  const plainText = $derived(
    saved ? transcriptPlainText(saved.segments, saved.diarized, getLang()) : "",
  );
  const activeIndex = $derived(
    saved ? segmentAtTime(saved.segments, positionMs) : -1,
  );
  const phaseLabel = $derived(
    phase ? transcriptionPhaseLabel(phase, getLang()) : null,
  );

  function stopPoll(): void {
    if (pollTimer !== null) {
      window.clearInterval(pollTimer);
      pollTimer = null;
    }
  }

  function startPoll(): void {
    stopPoll();
    pollTimer = window.setInterval(() => void refreshStatus(), 1000);
  }

  /** Terminal snapshot: persist a finished result, surface an error. */
  async function applyStatus(status: TranscriptionStatus): Promise<void> {
    progress = status.progress;
    phase = status.phase ?? null;
    if (status.state === "done" && status.result != null) {
      stopPoll();
      running = false;
      await finishWithResult(status.result);
    } else if (status.state === "error") {
      stopPoll();
      running = false;
      const parsed = parseTranscriptionError(status.error ?? "internal");
      errorCode = parsed.code;
      missingIds =
        status.missingModelIds != null && status.missingModelIds.length > 0
          ? status.missingModelIds
          : parsed.missingModelIds;
    }
  }

  async function refreshStatus(): Promise<void> {
    try {
      await applyStatus(await statusFn(itemId));
    } catch (failure) {
      stopPoll();
      running = false;
      loadError = friendlyBackendError(failure, getLang());
    }
  }

  async function finishWithResult(result: TranscriptionResult): Promise<void> {
    if (result.segments.length === 0) {
      emptyNotice = true;
      return;
    }
    busy = true;
    try {
      saved = await persistFn(itemId, result);
      emptyNotice = false;
      markTranscriptTerminalSettled(itemId);
    } catch (failure) {
      loadError = friendlyBackendError(failure, getLang());
    } finally {
      busy = false;
    }
  }

  async function start(): Promise<void> {
    if (busy || running) return;
    // «Volver a transcribir» replaces the saved row: first tap arms.
    if (needsReplaceConfirm(saved) && !replaceArmed) {
      replaceArmed = true;
      return;
    }
    replaceArmed = false;
    deleteArmed = false;
    errorCode = null;
    missingIds = [];
    loadError = null;
    emptyNotice = false;
    copied = false;
    busy = true;
    try {
      const audioPath = await resolvePathFn(itemId, audioRelPath);
      clearTranscriptTerminalSettled(itemId);
      await startFn(itemId, audioPath, { diarize });
      running = true;
      progress = 0;
      phase = null;
      startPoll();
    } catch (failure) {
      const parsed = parseTranscriptionError(failure);
      errorCode = parsed.code;
      missingIds = parsed.missingModelIds;
    } finally {
      busy = false;
    }
  }

  async function cancel(): Promise<void> {
    if (busy || !running) return;
    busy = true;
    try {
      await cancelFn();
    } catch {
      // Best-effort: the poll stops either way.
    } finally {
      stopPoll();
      running = false;
      busy = false;
      errorCode = "cancelled";
      missingIds = [];
    }
  }

  async function removeTranscript(): Promise<void> {
    if (busy) return;
    // Two-tap confirmation, like the model delete.
    if (!deleteArmed) {
      deleteArmed = true;
      return;
    }
    busy = true;
    try {
      await clearFn(itemId);
      markTranscriptTerminalSettled(itemId);
      saved = null;
      deleteArmed = false;
      replaceArmed = false;
      copied = false;
    } catch (failure) {
      loadError = friendlyBackendError(failure, getLang());
    } finally {
      busy = false;
    }
  }

  async function copyText(): Promise<void> {
    if (plainText.length === 0 || busy) return;
    try {
      await navigator.clipboard.writeText(plainText);
      copied = true;
    } catch {
      // No clipboard in this webview: leave the text selected so the
      // user copies it by hand instead of showing «Copiado».
      copied = false;
      copyEl?.focus();
      copyEl?.select();
    }
  }

  // Reattach on mount and on every interview change: a running job
  // found here keeps polling; a finished one persists and shows.
  $effect(() => {
    const id = itemId;
    if (id === seenId) return;
    seenId = id;
    stopPoll();
    loading = true;
    saved = null;
    running = false;
    progress = 0;
    phase = null;
    busy = false;
    diarize = false;
    errorCode = null;
    missingIds = [];
    loadError = null;
    emptyNotice = false;
    copied = false;
    replaceArmed = false;
    deleteArmed = false;
    void (async () => {
      try {
        const [stored, status] = await Promise.all([
          getFn(id).catch(() => null),
          statusFn(id).catch(() => null),
        ]);
        if (id !== itemId) return;
        saved = stored;
        if (status?.state === "running") {
          clearTranscriptTerminalSettled(id);
          running = true;
          progress = status.progress;
          phase = status.phase ?? null;
          startPoll();
        } else if (
          status?.state === "done" &&
          status.result != null &&
          !isTranscriptTerminalSettled(id)
        ) {
          await finishWithResult(status.result);
        } else if (status?.state === "error") {
          const parsed = parseTranscriptionError(status.error ?? "internal");
          errorCode = parsed.code;
          missingIds =
            status.missingModelIds != null && status.missingModelIds.length > 0
              ? status.missingModelIds
              : parsed.missingModelIds;
        }
      } catch (failure) {
        if (id === itemId) loadError = friendlyBackendError(failure, getLang());
      } finally {
        if (id === itemId) loading = false;
      }
    })();
    return () => {
      stopPoll();
    };
  });
</script>

<section class="tx" aria-label={s.transcriptSection}>
  {#if !loading && running}
    <!-- Running: title + status on the left, Cancelar on the right, the
      progress bar under both (one compact block instead of three rows). -->
    <div class="tx-head">
      <div class="tx-head-text">
        <h3 class="eyebrow">{s.transcriptSection}</h3>
        <p class="meta" data-testid="transcription-progress">
          {#if phaseLabel}{phaseLabel} · {/if}{progress} %
        </p>
      </div>
      <button
        type="button"
        class="btn btn-ghost tx-cancel"
        data-testid="cancel-transcription"
        onclick={() => void cancel()}
        disabled={busy}
      >
        {s.cancel}
      </button>
    </div>
  {:else if !loading && !saved}
    <!-- Idle: «Separar hablantes» captions its toggle box like the
      section title, both eyebrows on one line over the 50/50 row. -->
    <div class="tx-cap-row">
      <h3 class="eyebrow">{s.transcriptSection}</h3>
      <label class="eyebrow tx-cap" for={diarizeId}>{s.separateSpeakers}</label>
    </div>
  {:else}
    <h3 class="eyebrow">{s.transcriptSection}</h3>
  {/if}
  {#if loading}
    <p class="loading" role="status">{s.loading}</p>
  {:else}
    {#if running}
      <progress max={100} value={progress} aria-label={s.transcriptSection}></progress>
    {:else if saved}
      {#if saved.segments.length === 0}
        <p class="meta" role="status">{s.transcriptEmpty}</p>
      {:else}
        {#if saved.segments.length > 1}
          <label class="search-field">
            <Icon name="search" size={20} />
            <input
              type="search"
              bind:value={searchQuery}
              placeholder={getLang() === "es" ? "Buscar" : "Search"}
              aria-label={getLang() === "es" ? "Buscar en la transcripción" : "Search transcript"}
            />
          </label>
        {/if}
        {@const q = searchQuery.trim().toLowerCase()}
        <ol class="tx-list" data-testid="transcript-list">
          {#each saved.segments as segment, index (index)}
            {@const row = rows[index]}
            {#if !q || segment.text.toLowerCase().includes(q) || (row?.speaker ?? "").toLowerCase().includes(q)}
              <li>
                <button
                  type="button"
                  class="tx-seg"
                  class:active={index === activeIndex}
                  data-testid="transcript-segment"
                  onclick={() => onSeek(segment.startMs)}
                  aria-label={`[${row?.time ?? ""}] ${row?.speaker ? row.speaker + ": " : ""}${segment.text}`}
                >
                  <b>[{row?.time ?? ""}]</b>
                  {#if row?.speaker}
                    <span class="tx-speaker" style:color={speakerColor(row.speaker)}>{row.speaker}:</span>
                  {/if}
                  <span>{segment.text}</span>
                </button>
              </li>
            {/if}
          {/each}
        </ol>
      {/if}
      <div class="tx-start-row">
        <button
          type="button"
          class="btn btn-secondary"
          data-testid="copy-transcript"
          onclick={() => void copyText()}
          disabled={busy}
        >
          {copied ? s.ocrCopied : s.transcriptCopy}
        </button>
        <button
          type="button"
          class="btn btn-ghost danger-ghost"
          data-testid="delete-transcript"
          onclick={() => void removeTranscript()}
          disabled={busy}
        >
          {deleteArmed ? s.transcriptDeleteArmed : s.transcriptDelete}
        </button>
      </div>
      <div class="tx-cap-row">
        <span aria-hidden="true"></span>
        <label class="eyebrow tx-cap" for={diarizeId}>{s.separateSpeakers}</label>
      </div>
      <div class="tx-start-row">
        <button
          type="button"
          class="btn btn-ghost"
          data-testid="retranscribe"
          onclick={() => void start()}
          disabled={busy}
        >
          {replaceArmed ? s.transcriptReplaceArmed : s.transcribeAgain}
        </button>
        <label class="tx-speakers" class:on={diarize} for={diarizeId}>
          <input
            id={diarizeId}
            type="checkbox"
            class="switch"
            data-testid="separate-speakers"
            bind:checked={diarize}
            disabled={busy}
          />
        </label>
      </div>
      <!-- Clipboard fallback target (selected by hand when writeText fails). -->
      <textarea
        class="tx-copy"
        readonly
        tabindex={-1}
        aria-hidden="true"
        value={plainText}
        bind:this={copyEl}
      ></textarea>
    {:else}
      <div class="tx-start-row">
        <button
          type="button"
          class="btn btn-primary"
          data-testid="transcribe"
          onclick={() => void start()}
          disabled={busy}
        >
          {s.transcribe}
        </button>
        <label class="tx-speakers" class:on={diarize} for={diarizeId}>
          <input
            id={diarizeId}
            type="checkbox"
            class="switch"
            data-testid="separate-speakers"
            bind:checked={diarize}
            disabled={busy}
          />
        </label>
      </div>
      <p class="hint">{hint}</p>
    {/if}
    {#if emptyNotice}
      <p class="meta" role="status">{s.transcriptEmpty}</p>
    {/if}
    {#if loadError}
      <div class="banner banner-danger" role="alert">
        <Icon name="warning" size={18} /><span>{loadError}</span>
      </div>
    {/if}
    {#if errorCode && errorCode !== "cancelled"}
      <div
        class="banner {errorCode === 'models_missing' ? 'banner-warning' : 'banner-danger'}"
        role="alert"
        data-testid="transcription-error"
      >
        <Icon name="warning" size={18} /><span
          >{transcriptionErrorMessage(errorCode, missingIds, getLang())}</span
        >
        {#if errorCode === "models_missing"}
          <a class="btn btn-secondary" data-testid="go-models" href={hashFor({ screen: "settings" })}>
            {s.modelsManage}
          </a>
        {/if}
      </div>
    {:else if errorCode === "cancelled"}
      <p class="meta" role="status">{transcriptionErrorMessage(errorCode, missingIds, getLang())}</p>
    {/if}
  {/if}
</section>

<style>
  .tx {
    display: flex;
    flex-direction: column;
    gap: var(--sp-2);
    padding: var(--sp-3);
    background: var(--surface);
    border: 1px solid var(--hair);
    border-radius: var(--r12);
  }

  .tx .eyebrow {
    margin: 0;
  }

  progress {
    width: 100%;
    height: 12px;
  }

  .tx-list {
    list-style: none;
    margin: 0;
    padding: 0;
    display: flex;
    flex-direction: column;
    gap: var(--sp-1);
    max-height: 16rem;
    overflow-y: auto;
  }

  .tx-seg {
    display: block;
    width: 100%;
    text-align: left;
    padding: var(--sp-2) var(--sp-3);
    background: var(--elevated);
    border: 1px solid var(--hair);
    border-radius: var(--r8);
    font-size: var(--fs-sm);
    line-height: var(--lh-body);
    min-height: 48px;
  }

  .tx-seg.active {
    border-color: var(--accent);
  }

  .tx-seg b {
    font-variant-numeric: tabular-nums;
    margin-right: var(--sp-1);
  }

  .tx-speaker {
    font-weight: 700;
    margin-right: var(--sp-1);
  }

  /* Clipboard fallback: focusable for select(), invisible otherwise. */
  .tx-copy {
    position: absolute;
    width: 1px;
    height: 1px;
    opacity: 0;
    pointer-events: none;
  }

  /* Transcribir + Separar hablantes on one 50/50 row (like the editor's
     Aplanar / Corregir pair): same height, the toggle boxed as a button. */
  .tx-start-row {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 10px;
    align-items: stretch;
  }

  .tx-start-row .btn {
    width: 100%;
    min-height: var(--touch-min);
  }

  .tx-speakers {
    display: flex;
    flex-direction: row;
    align-items: center;
    justify-content: center;
    min-width: 0;
    min-height: var(--touch-min);
    padding: var(--sp-2);
    border: 1px solid var(--hair);
    border-radius: var(--r10);
    background: var(--raised);
    cursor: pointer;
  }

  .tx-speakers.on {
    border-color: var(--accent);
    background: var(--accent-soft);
  }


  .tx-speakers .switch {
    flex: none;
  }

  .tx-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: var(--sp-3);
  }

  .tx-head-text {
    display: flex;
    flex-direction: column;
    gap: 2px;
    min-width: 0;
  }

  .tx-head-text .eyebrow,
  .tx-head-text .meta {
    margin: 0;
  }

  .tx-cancel {
    flex: none;
    min-height: var(--touch-min);
    padding: 0 var(--sp-4);
  }

  /* Two eyebrow captions over the 50/50 row: left column free (or the
     section title), right column names the toggle below it. */
  .tx-cap-row {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 10px;
    align-items: end;
  }

  .tx-cap-row .eyebrow {
    margin: 0;
  }

  .tx-cap {
    cursor: pointer;
  }
</style>
