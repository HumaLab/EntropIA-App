<!-- I5 interview transcription panel (07 `s-ent-det` + `ov-speaker`).
  On-demand «Transcribir» with «Separar hablantes», phases + Cancelar,
  viewer where tapping a segment seeks the player, speaker rename in a
  BottomSheet, copy/edit/re-run/delete with armed confirmation.
  The job runs in the Android foreground service: leaving and
  re-entering reattaches through `transcription_status` (polling is the
  contract). Leaving never cancels; only «Cancelar» does. -->
<script lang="ts">
  import { currentStrings, getLang } from "./i18n";
  import { friendlyBackendError } from "./errors";
  import Icon from "./ui/Icon.svelte";
  import BottomSheet from "./ui/BottomSheet.svelte";
  import "./ui/InterviewStyles.css";
  import { hashFor } from "./router";
  import {
    cancelTranscription,
    forgetEmptyTranscript,
    getTranscriptionStatus,
    parseTranscriptionError,
    persistTranscript,
    rememberEmptyTranscript,
    resolveTranscriptView,
    startTranscription,
    wasEmptyTranscript,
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
    applyTranscriptEdit,
    needsReplaceConfirm,
    renameTranscriptSpeaker,
    segmentAtTime,
    transcribeHint,
    transcriptionErrorMessage,
    transcriptionPhaseLabel,
    transcriptPlainText,
    transcriptSpeakerIds,
    transcriptViewerRows,
  } from "./transcript-view";

  interface Props {
    itemId: string;
    audioRelPath: string;
    positionMs?: number;
    onSeek: (ms: number) => void;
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
  let errorCode = $state<TranscriptionErrorCode | null>(null);
  let missingIds = $state<string[]>([]);
  let loadError = $state<string | null>(null);
  let emptyNotice = $state(false);
  let copied = $state(false);
  let replaceArmed = $state(false);
  let deleteArmed = $state(false);
  let editing = $state(false);
  let editText = $state("");
  let renameOpen = $state(false);
  let renameId = $state("");
  let renameName = $state("");
  let copyEl: HTMLTextAreaElement | null = $state(null);
  let pollTimer = $state<number | null>(null);
  let seenId: string | null = null;
  /** T37: a start is in flight until the service reports running (or a
   * terminal state). While set, an `idle` snapshot keeps polling
   * instead of resolving to the saved row and stopping the new job. */
  let startInFlight = $state(false);
  let startIdlePolls = $state(0);
  /** Bound for the start gap: ~12 s of `idle` before giving up. */
  const START_IDLE_POLL_MAX = 12;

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
  const speakerIds = $derived(saved ? transcriptSpeakerIds(saved.segments) : []);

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

  async function applyStatus(status: TranscriptionStatus): Promise<void> {
    // I8/T37 reattach: one decision over the snapshot, the saved row
    // and the remembered empty marker (see resolveTranscriptView).
    // `fresh` (idle mid-poll, i.e. the start gap before the service
    // reports) keeps polling; every terminal view stops it.
    const view = resolveTranscriptView(
      status,
      saved,
      wasEmptyTranscript(itemId),
      startInFlight ? { startInFlight: true } : undefined,
    );
    if (startInFlight) {
      // The flag only bridges the start gap: a live or terminal state
      // clears it, and past the bound it drops so the stored view
      // resolves instead of polling forever.
      if (status.state === "running" || status.state === "done" || status.state === "error") {
        startInFlight = false;
        startIdlePolls = 0;
      } else {
        startIdlePolls += 1;
        if (startIdlePolls > START_IDLE_POLL_MAX) startInFlight = false;
      }
    }
    if (view.view === "running") {
      progress = status.progress;
      phase = status.phase ?? null;
      return;
    }
    if (view.view === "fresh") return;
    stopPoll();
    running = false;
    if (view.view === "transcript") {
      if (status.state === "done" && status.result != null && status.result.segments.length > 0) {
        await finishWithResult(status.result);
      }
      return;
    }
    if (view.view === "empty") {
      if (status.state === "done" && status.result != null && status.result.segments.length === 0) {
        await finishWithResult(status.result);
      } else {
        // Done without a result, or a wiped status with a remembered
        // empty run: the saved row (if any) already renders.
        emptyNotice = true;
      }
      return;
    }
    errorCode = view.code;
    missingIds = view.missingModelIds;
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
      // Near-silence: nothing the store accepts, so the terminal state
      // is remembered out-of-band for the next remount (I8/T37).
      rememberEmptyTranscript(itemId);
      emptyNotice = true;
      return;
    }
    busy = true;
    try {
      saved = await persistFn(itemId, result);
      forgetEmptyTranscript(itemId);
      emptyNotice = false;
    } catch (failure) {
      loadError = friendlyBackendError(failure, getLang());
    } finally {
      busy = false;
    }
  }

  async function start(): Promise<void> {
    if (busy || running) return;
    if (needsReplaceConfirm(saved) && !replaceArmed) {
      replaceArmed = true;
      return;
    }
    replaceArmed = false;
    deleteArmed = false;
    editing = false;
    errorCode = null;
    missingIds = [];
    loadError = null;
    emptyNotice = false;
    forgetEmptyTranscript(itemId);
    copied = false;
    busy = true;
    try {
      const audioPath = await resolvePathFn(itemId, audioRelPath);
      await startFn(itemId, audioPath, { diarize });
      running = true;
      startInFlight = true;
      startIdlePolls = 0;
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
    if (!deleteArmed) {
      deleteArmed = true;
      return;
    }
    busy = true;
    try {
      await clearFn(itemId);
      forgetEmptyTranscript(itemId);
      saved = null;
      deleteArmed = false;
      replaceArmed = false;
      copied = false;
      editing = false;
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
      copied = false;
      copyEl?.focus();
      copyEl?.select();
    }
  }

  function openEdit(): void {
    if (!saved || busy) return;
    editText = saved.segments.map((segment) => segment.text).join("\n");
    editing = true;
  }

  async function saveEdit(): Promise<void> {
    if (!saved || busy) return;
    const lines = editText.split("\n");
    const next = applyTranscriptEdit(saved.segments, lines);
    if (next.every((segment, index) => segment.text === saved?.segments[index]?.text)) {
      editing = false;
      return;
    }
    busy = true;
    try {
      saved = await persistFn(itemId, {
        segments: next.map((segment) => ({
          startMs: segment.startMs,
          endMs: segment.endMs,
          text: segment.text,
          speaker: segment.speaker ?? null,
        })),
        models: saved.models.map((model) => ({
          modelId: model.modelId,
          modelVersion: model.modelVersion,
          modelSha256: model.modelSha256,
        })),
        diarized: saved.diarized,
      });
      editing = false;
    } catch (failure) {
      loadError = friendlyBackendError(failure, getLang());
    } finally {
      busy = false;
    }
  }

  function openRename(): void {
    if (!saved || speakerIds.length === 0 || busy) return;
    renameId = speakerIds[0] ?? "";
    renameName = renameId;
    renameOpen = true;
  }

  async function saveRename(): Promise<void> {
    if (!saved || busy || !renameId) return;
    const next = renameTranscriptSpeaker(saved.segments, renameId, renameName);
    renameOpen = false;
    busy = true;
    try {
      saved = await persistFn(itemId, {
        segments: next.map((segment) => ({
          startMs: segment.startMs,
          endMs: segment.endMs,
          text: segment.text,
          speaker: segment.speaker ?? null,
        })),
        models: saved.models.map((model) => ({
          modelId: model.modelId,
          modelVersion: model.modelVersion,
          modelSha256: model.modelSha256,
        })),
        diarized: saved.diarized,
      });
    } catch (failure) {
      loadError = friendlyBackendError(failure, getLang());
    } finally {
      busy = false;
    }
  }

  $effect(() => {
    const id = itemId;
    if (id === seenId) return;
    seenId = id;
    stopPoll();
    loading = true;
    saved = null;
    running = false;
    startInFlight = false;
    startIdlePolls = 0;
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
    editing = false;
    editText = "";
    renameOpen = false;
    renameId = "";
    renameName = "";
    void (async () => {
      try {
        const [stored, status] = await Promise.all([
          getFn(id).catch(() => null),
          statusFn(id).catch(() => null),
        ]);
        if (id !== itemId) return;
        saved = stored;
        // I8/T37 reattach: the decision consults the stored row and the
        // remembered empty marker, so a done snapshot without a result
        // (or an idle one after the native state was wiped) reloads the
        // saved transcript instead of showing a fresh button.
        const view = resolveTranscriptView(status, stored, wasEmptyTranscript(id));
        if (view.view === "running") {
          running = true;
          progress = status?.progress ?? 0;
          phase = status?.phase ?? null;
          startPoll();
        } else if (view.view === "transcript") {
          if (status?.state === "done" && status.result != null && status.result.segments.length > 0) {
            await finishWithResult(status.result);
          }
        } else if (view.view === "empty") {
          // T37: a done run with no speech is remembered here too, so
          // the notice survives a remount like the poll path does.
          if (
            status?.state === "done" &&
            status.result != null &&
            Array.isArray(status.result.segments) &&
            status.result.segments.length === 0
          ) {
            rememberEmptyTranscript(id);
          }
          emptyNotice = true;
        } else if (view.view === "error") {
          errorCode = view.code;
          missingIds = view.missingModelIds;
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

<section class="iv-fgroup" aria-label={s.transcriptSection}>
  <h3>{s.transcriptSection}</h3>
  <p class="hint">{s.transcriptTouchHint}</p>
  {#if loading}
    <p class="loading" role="status">{s.loading}</p>
  {:else if running}
    <p class="mono" role="status" data-testid="transcription-progress" style="margin:0 0 4px;font-size:13px">
      {#if phaseLabel}{phaseLabel} · {/if}{progress} %
    </p>
    <div class="iv-progbar"><i style={`width: ${Math.max(0, Math.min(100, progress))}%`}></i></div>
    <div class="iv-btnrow">
      <button
        type="button"
        class="btn btn-ghost"
        data-testid="cancel-transcription"
        onclick={() => void cancel()}
        disabled={busy}
      >
        {s.cancel}
      </button>
    </div>
  {:else if saved && saved.segments.length > 0}
    <div id="txList" data-testid="transcript-list">
      {#each saved.segments as segment, index (index)}
        {@const row = rows[index]}
        <button
          type="button"
          class="iv-trseg"
          data-testid="transcript-segment"
          aria-current={index === activeIndex ? "true" : "false"}
          onclick={() => onSeek(segment.startMs)}
          aria-label={`[${row?.time ?? ""}] ${row?.speaker ? row.speaker + ": " : ""}${segment.text}. ${s.tapToJump.replace("{time}", row?.time ?? "")}`}
        >
          <span class="sp">{#if row?.speaker}{row.speaker} · {/if}{row?.time ?? ""}</span>
          <p>{segment.text}</p>
          <span class="t">{s.tapToJump.replace("{time}", row?.time ?? "")}</span>
        </button>
      {/each}
    </div>
    {#if editing}
      <div class="field">
        <label class="field-label" for="txEditArea">{s.editTranscript}</label>
        <textarea
          id="txEditArea"
          class="input"
          rows={4}
          bind:value={editText}
          disabled={busy}
          data-testid="edit-transcript-text"
        ></textarea>
      </div>
      <div class="iv-btnrow">
        <button
          type="button"
          class="btn btn-primary"
          data-testid="save-edit"
          onclick={() => void saveEdit()}
          disabled={busy}
        >
          <Icon name="check" size={20} />{s.saveText}
        </button>
        <button
          type="button"
          class="btn btn-ghost"
          onclick={() => (editing = false)}
          disabled={busy}
        >
          {s.cancel}
        </button>
      </div>
    {:else}
      <div class="iv-btnrow">
        <button
          type="button"
          class="btn btn-secondary"
          data-testid="copy-transcript"
          onclick={() => void copyText()}
          disabled={busy}
        >
          <Icon name="copy" size={20} />{copied ? s.ocrCopied : s.transcriptCopy}
        </button>
        <button
          type="button"
          class="btn btn-ghost"
          data-testid="edit-transcript"
          onclick={openEdit}
          disabled={busy}
        >
          <Icon name="edit" size={20} />{s.editTranscript}
        </button>
      </div>
      <div class="iv-btnrow">
        <button
          type="button"
          class="btn btn-ghost"
          data-testid="retranscribe"
          onclick={() => void start()}
          disabled={busy}
        >
          {replaceArmed ? s.transcriptReplaceArmed : s.transcribeAgain}
        </button>
        {#if saved.diarized && speakerIds.length > 0}
          <button
            type="button"
            class="btn btn-ghost"
            data-testid="rename-speaker"
            onclick={openRename}
            disabled={busy}
          >
            <Icon name="edit" size={20} />{s.renameSpeaker}
          </button>
        {/if}
      </div>
      <div class="iv-btnrow">
        <button
          type="button"
          class="btn btn-danger"
          data-testid="delete-transcript"
          onclick={() => void removeTranscript()}
          disabled={busy}
        >
          <Icon name="trash" size={20} />{deleteArmed ? s.transcriptDeleteArmed : s.transcriptDelete}
        </button>
      </div>
    {/if}
    <textarea
      class="tx-copy"
      readonly
      tabindex={-1}
      aria-hidden="true"
      value={plainText}
      bind:this={copyEl}
    ></textarea>
  {:else}
    {#if emptyNotice || (saved && saved.segments.length === 0)}
      <!-- Empty result (near-silence): the notice sits on top and the
        standard start controls stay below it — «Separar hablantes»
        must remain available so the retry can run diarized (the
        empty state previously replaced the controls and lost it). -->
      <div class="iv-banner warn" role="status">
        <Icon name="warning" size={18} />
        <div>
          <b>{s.transcriptEmpty}</b>
        </div>
      </div>
    {/if}
    <div class="iv-btnrow">
      <button
        type="button"
        class="btn btn-primary"
        data-testid="transcribe"
        onclick={() => void start()}
        disabled={busy}
      >
        <Icon name="txt" size={20} />{replaceArmed ? s.transcriptReplaceArmed : s.transcribe}
      </button>
    </div>
    <label class="iv-switchrow">
      <span>{s.separateSpeakers}</span>
      <input
        type="checkbox"
        class="switch"
        data-testid="separate-speakers"
        bind:checked={diarize}
        disabled={busy}
      />
    </label>
    <p class="hint">{hint}</p>
  {/if}
  {#if loadError}
    <div class="banner banner-danger" role="alert">
      <Icon name="warning" size={18} /><span>{loadError}</span>
    </div>
  {/if}
  {#if errorCode && errorCode !== "cancelled"}
    <div
      class="iv-banner {errorCode === 'models_missing' ? 'warn' : 'bad'}"
      role="alert"
      data-testid="transcription-error"
    >
      <Icon name="warning" size={18} />
      <div>
        <b>{transcriptionErrorMessage(errorCode, missingIds, getLang())}</b>
        {#if errorCode === "models_missing"}
          <div class="iv-btnrow">
            <a class="btn btn-secondary" data-testid="go-models" href={hashFor({ screen: "settings" })}>
              {s.modelsManage}
            </a>
            <button type="button" class="btn btn-ghost" onclick={() => void start()} disabled={busy}>
              {s.retry}
            </button>
          </div>
        {/if}
      </div>
    </div>
  {:else if errorCode === "cancelled"}
    <p class="meta" role="status">{transcriptionErrorMessage(errorCode, missingIds, getLang())}</p>
  {/if}
</section>

<BottomSheet open={renameOpen} label={s.renameSpeaker} onClose={() => (renameOpen = false)}>
  <div class="field">
    <label class="field-label" for="spSelect">{s.speakerField}</label>
    <select
      id="spSelect"
      class="input"
      bind:value={renameId}
      disabled={busy}
      onchange={() => {
        renameName = renameId;
      }}
    >
      {#each speakerIds as id (id)}
        <option value={id}>{id}</option>
      {/each}
    </select>
  </div>
  <div class="field">
    <label class="field-label" for="spNewName">{s.newNameField}</label>
    <input
      id="spNewName"
      class="input"
      bind:value={renameName}
      placeholder={s.newNamePlaceholder}
      maxlength={200}
      disabled={busy}
    />
  </div>
  <div class="iv-btnrow">
    <button
      type="button"
      class="btn btn-primary"
      data-testid="save-speaker"
      onclick={() => void saveRename()}
      disabled={busy || renameName.trim().length === 0}
    >
      {s.save}
    </button>
    <button type="button" class="btn btn-ghost" onclick={() => (renameOpen = false)} disabled={busy}>
      {s.cancel}
    </button>
  </div>
</BottomSheet>

<style>
  .mono {
    font-family: ui-monospace, "Roboto Mono", Menlo, Consolas, monospace;
    font-variant-numeric: tabular-nums;
  }

  /* Clipboard fallback: focusable for select(), invisible otherwise. */
  .tx-copy {
    position: absolute;
    width: 1px;
    height: 1px;
    opacity: 0;
    pointer-events: none;
  }
</style>
