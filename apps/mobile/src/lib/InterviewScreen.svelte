<script lang="ts">
  import { onDestroy, onMount } from "svelte";
  import { convertFileSrc } from "@tauri-apps/api/core";
  import {
    listInputDevices,
    listRecordings,
    pauseRecording,
    recordingLevel,
    recordingStatus,
    recoveryReport,
    resumeInterrupted,
    resumeRecording,
    startRecording,
    stopRecording,
    type CaptureRecordingStatus,
    type InputDevice,
  } from "./capture";
  import FichaForm from "./FichaForm.svelte";
  import ItemDelete from "./ItemDelete.svelte";
  import { currentStrings, getLang, lang } from "./i18n";
  import { friendlyBackendError } from "./errors";
  import {
    DEFAULT_CONSENT_FORMULA,
    LEVEL_POLL_MS,
    defaultInterviewerName,
    fillConsentFormula,
    formatMarkerMs,
    interviewRecordingKey,
    markLaterGate,
    matchInterruptedReport,
    normalizeLevel,
    type InterruptedReport,
  } from "./interview";
  import { formatItemDate, isCancelled, resolveItemTitle } from "./items";
  import {
    INPUT_DEVICE_SETTING_KEY,
    STOP_REASON_LOW_SPACE,
    findAdoptableFinished,
    formatClock,
    hasLowSpaceWarning,
    inputChangedMessage,
    inputFallbackMessage,
    interruptedLabel,
    interruptionBanner,
    isResumeBlockedByCall,
    lowSpaceWarningText,
    missingInterruptionMarkers,
    resolveMarkerMs,
    resolveRecoveredStopFile,
    resolveSelectedInput,
    shouldAddInterruptionMarker,
    shouldRegisterLowSpaceStop,
    shouldShowInputSelector,
    stateLabel,
    stopReasonMessage,
    type PreviousRecordingState,
  } from "./recording-ui";
  import {
    addMarker,
    deleteItem,
    getSetting,
    listBatches,
    registerFile,
    setConsent,
    setSetting,
    type ItemDetail,
  } from "./store";

  interface Props {
    item: ItemDetail;
    refresh: () => Promise<void>;
    goBatch: () => void;
  }

  let { item, refresh, goBatch }: Props = $props();
  const s = currentStrings();

  function recKey(): string {
    return interviewRecordingKey(item.id);
  }

  let loading = $state(true);
  let error = $state<string | null>(null);
  let busy = $state(false);
  let starting = $state(false);

  // Ajustes + batch context for the formula and defaults.
  let formulaTemplate = $state("");
  let formulaVersion = $state(1);
  let defaultsJson = $state("{}");
  let batchName = $state("");
  let formulaFromSettings = $state(true);
  let recPath = $state<string | null>(null);
  let interrupted = $state<InterruptedReport | null>(null);
  let downgraded = $state(false);

  // Recorder polling.
  let recorder = $state<CaptureRecordingStatus>({ state: "idle", elapsedMs: 0, sizeBytes: 0 });
  let level = $state(0);
  let statusTimer = $state<number | null>(null);
  let levelTimer = $state<number | null>(null);

  // Consent toggles, off by default (PLAN «Consentimiento oral» 1).
  let allowTranscription = $state(false);
  let allowCloud = $state(false);
  let markerText = $state("");

  // Denied flow: confirm deletion inline, asked again on every open.
  let confirmDelete = $state(false);

  // Resume join point, mirrored into the store markers on stop.
  let joiningMs = $state<number | null>(null);

  // T7 S5c external mic pick (pre-recording step only). Null = built-in,
  // which keeps the default path with no setPreferredDevice call.
  let inputs = $state<InputDevice[]>([]);
  let selectedMicId = $state<string | null>(null);

  const showMicSelector = $derived(shouldShowInputSelector(inputs));
  const micBuiltinLabel = $derived(s.micBuiltin);
  const inputFallbackNote = $derived(
    recorder.inputFallback ? inputFallbackMessage(lang) : null,
  );
  const inputChangedNote = $derived(
    recorder.inputChanged ? inputChangedMessage(lang) : null,
  );

  // Marked-later playback (no seeking: reaching a point proves it was heard).
  let audioEl = $state<HTMLAudioElement | null>(null);
  let audioSrc = $state<string | null>(null);
  let listenedMs = $state(0);
  let currentPosMs = $state(0);
  let playing = $state(false);
  let markedBy = $state("");

  // L5: an interview left before anything was recorded leaves no record.
  let recordedRef = $state(false);

  const audioFile = $derived(item.files.find((file) => file.role === "audio") ?? null);
  const consent = $derived(item.consent);
  const hasAudio = $derived(audioFile !== null);
  const isDenied = $derived(consent?.status === "denied");
  function joinKey(): string {
    return `interview.join.${item.id}`;
  }

  const intervieweeName = $derived.by(() => {
    if (!Array.isArray(item.participants)) return null;
    for (const entry of item.participants as unknown[]) {
      if (
        typeof entry === "object" &&
        entry !== null &&
        (entry as { role?: unknown }).role === "interviewee" &&
        typeof (entry as { name?: unknown }).name === "string"
      ) {
        return (entry as { name: string }).name;
      }
    }
    return null;
  });

  const todayLabel = $derived.by(() => {
    try {
      return new Date().toLocaleDateString(lang === "en" ? "en-US" : "es-UY");
    } catch {
      return new Date().toLocaleDateString();
    }
  });

  const filledFormula = $derived(
    fillConsentFormula(formulaFromSettings && formulaTemplate ? formulaTemplate : DEFAULT_CONSENT_FORMULA, {
      interviewee: intervieweeName,
      project: batchName,
      date: todayLabel,
    }),
  );

  const markGate = $derived(
    markLaterGate({
      status: consent?.status ?? "pending",
      hasAudio,
      listenedMs,
      candidateMs: currentPosMs,
      startMs: consent?.startMs ?? 0,
    }),
  );

  const defaultMarkerName = $derived(
    defaultInterviewerName(defaultsJson) ?? s.defaultUserName,
  );

  function failureMessage(failure: unknown): string {
    return friendlyBackendError(failure, getLang());
  }

  function stopTimers(): void {
    if (statusTimer !== null) {
      window.clearInterval(statusTimer);
      statusTimer = null;
    }
    if (levelTimer !== null) {
      window.clearInterval(levelTimer);
      levelTimer = null;
    }
  }

  function trackWhileActive(): void {
    stopTimers();
    statusTimer = window.setInterval(() => void pollStatus(), 1000);
    levelTimer = window.setInterval(() => void pollLevel(), LEVEL_POLL_MS);
  }

  // Terminal deadline for a resolved start that never leaves idle (R3).
  let startAttemptAt = $state<number | null>(null);

  // T6 S5b banner for an interrupted pause (ongoing call vs. tap Resume).
  const interruptionNote = $derived(interruptionBanner(recorder, lang));

  // T6 S5b M1 interruption ms already added this screen session. Guards
  // the sync paths when a refresh fails and `item.markers` goes stale:
  // a successful add is never retried.
  let addedInterruptionMs: number[] = [];

  /** Store markers plus the ones added above (stale-refresh guard). */
  function knownMarkers(): { ms: number; text: string }[] {
    const lang = getLang();
    const extra = addedInterruptionMs.map((ms) => ({
      ms,
      text: lang === "en" ? "interruption" : "interrupción",
    }));
    return [...item.markers, ...extra];
  }

  async function pollStatus(): Promise<void> {
    try {
      const next = await recordingStatus();
      // S5a B1: register the kept file only when this screen saw the
      // recorder alive; a stale sticky reason with a fresh start pending
      // (previous idle) never registers.
      if (shouldRegisterLowSpaceStop(next, recorder.state)) {
        starting = false;
        startAttemptAt = null;
        stopTimers();
        recorder = next;
        let registerFailure: string | null = null;
        try {
          await stopAndRegister();
        } catch (failure) {
          if (!isCancelled(failure)) registerFailure = failureMessage(failure);
        }
        error =
          registerFailure ??
          stopReasonMessage(next.stopReason, getLang()) ??
          "Se detuvo la grabación por falta de espacio";
        await refresh().catch(() => {});
        return;
      }
      const previous = recorder;
      recorder = next;
      await maybeMarkInterruption(previous, next);
      // T6 S5b M1 durable list sync: catches any mark the transition
      // missed (e.g. a poll that raced the auto-pause).
      await syncMissingInterruptionMarkers(next.interruptionMarks ?? [], joiningMs);
      if (next.state !== "idle") starting = false;
      if (next.state === "idle" && starting && startAttemptAt !== null) {
        if (Date.now() - startAttemptAt > 30_000) {
          starting = false;
          startAttemptAt = null;
          stopTimers();
          error = s.startLatchError;
          return;
        }
      }
      if (next.state === "idle" && !starting) stopTimers();
      if (next.state === "error") {
        starting = false;
        startAttemptAt = null;
        stopTimers();
        if (next.error) error = next.error;
      }
    } catch (failure) {
      if (!isCancelled(failure)) error = failureMessage(failure);
    }
  }

  /**
   * T6 S5b: when a poll sees the transition to paused with
   * `pauseReason: interruption`, add one marker at the reported audio ms
   * (plus the join offset, M2) through the store (the ones the package
   * exports), exactly once. Window dedupe also covers a restart opening
   * onto the same pause.
   */
  async function maybeMarkInterruption(
    previous: PreviousRecordingState,
    next: CaptureRecordingStatus,
  ): Promise<void> {
    const toAdd = shouldAddInterruptionMarker(
      next,
      previous,
      knownMarkers(),
      getLang(),
      joiningMs ?? 0,
    );
    if (!toAdd) return;
    try {
      await addMarker(item.id, toAdd.ms, toAdd.text);
      addedInterruptionMs.push(toAdd.ms);
      await refresh();
    } catch (failure) {
      if (!isCancelled(failure)) error = failureMessage(failure);
    }
  }

  /**
   * T6 S5b M1 durable sync of session marks (segment-relative, shifted
   * by `joinMs` onto the joined timeline): adds every mark missing from
   * the store within ±1500 ms, once. Used on mount/restart, on polls and
   * after the stop (listing marks are already joined: pass 0 there).
   */
  async function syncMissingInterruptionMarkers(
    marks: number[],
    joinMs: number | null,
  ): Promise<void> {
    const pending = missingInterruptionMarkers(marks, joinMs ?? 0, knownMarkers(), getLang());
    if (pending.length === 0) return;
    try {
      for (const marker of pending) {
        await addMarker(item.id, marker.ms, marker.text);
        addedInterruptionMs.push(marker.ms);
      }
      await refresh();
    } catch (failure) {
      if (!isCancelled(failure)) error = failureMessage(failure);
    }
  }

  async function pollLevel(): Promise<void> {
    if (recorder.state !== "recording") {
      level = 0;
      return;
    }
    try {
      const reading = await recordingLevel();
      level = normalizeLevel(reading.amplitude);
    } catch {
      level = 0;
    }
  }

  function baseName(path: string): string {
    const parts = path.split("/");
    return parts[parts.length - 1] ?? path;
  }

  /**
   * Path of the stopped file when `stopRecording()` rejects (R3 keeps it).
   * T12: measured ADTS duration from the native listing only — no
   * wall-clock `elapsedMs` fallback, no fabricated 1 ms. Null leaves the
   * file for recovery (`stopAndRegister` rethrows the stop failure).
   */
  async function recoverStoppedFile(): Promise<{ path: string; durationMs: number } | null> {
    if (!recPath) return null;
    try {
      const list = await listRecordings();
      return resolveRecoveredStopFile(recPath, list);
    } catch {
      return null;
    }
  }

  async function registerCurrentAudio(path: string, durationMs: number): Promise<void> {
    await registerFile(item.id, "audio", path, undefined, Math.max(1, Math.floor(durationMs)));
    recPath = path;
    await setSetting(recKey(), path).catch(() => {});
  }

  /** Stop the recorder and register the audio; falls back to the kept file. */
  async function stopAndRegister(): Promise<void> {
    try {
      const stopped = await stopRecording();
      await registerCurrentAudio(stopped.path, stopped.durationMs);
    } catch (failure) {
      const recovered = await recoverStoppedFile();
      if (!recovered) throw failure;
      error = failureMessage(failure);
      await registerCurrentAudio(recovered.path, recovered.durationMs);
    }
    // T6 S5b M1 after-stop sync: the finished listing carries the
    // joined-timeline marks, so the offset here is 0.
    try {
      const list = await listRecordings();
      const entry = recPath
        ? (list.find((candidate) => candidate.name === baseName(recPath as string)) ?? null)
        : null;
      await syncMissingInterruptionMarkers(entry?.interruptionMarks ?? [], 0);
    } catch (failure) {
      if (!isCancelled(failure)) error = failureMessage(failure);
    }
    if (joiningMs !== null) {
      try {
        await addMarker(item.id, joiningMs, "corte");
      } catch (failure) {
        error = failureMessage(failure);
      }
      joiningMs = null;
      await setSetting(joinKey(), "").catch(() => {});
    }
    await pollStatus().catch(() => {});
    await refresh();
  }

  async function beginRecording(): Promise<void> {
    if (busy || starting) return;
    busy = true;
    error = null;
    try {
      const started = await startRecording(getLang(), selectedMicId);
      recPath = started.path;
      await setSetting(recKey(), started.path).catch(() => {});
      recordedRef = true;
      starting = true;
      startAttemptAt = Date.now();
      trackWhileActive();
      await pollStatus();
    } catch (failure) {
      if (!isCancelled(failure)) error = failureMessage(failure) || s.recordingStartError;
    } finally {
      busy = false;
    }
  }

  async function pause(): Promise<void> {
    if (busy) return;
    busy = true;
    error = null;
    try {
      await pauseRecording();
      await pollStatus();
    } catch (failure) {
      error = failureMessage(failure);
    } finally {
      busy = false;
    }
  }

  async function resume(): Promise<void> {
    if (busy) return;
    busy = true;
    error = null;
    try {
      await resumeRecording();
      await pollStatus();
    } catch (failure) {
      error = failureMessage(failure);
    } finally {
      busy = false;
    }
  }

  async function grantDuringRecording(): Promise<void> {
    if (busy) return;
    busy = true;
    error = null;
    try {
      await setConsent(item.id, {
        status: "granted",
        endMs: Math.max(1, Math.floor(recorder.elapsedMs)),
        formula: filledFormula,
        formulaVersion,
        allowTranscriptionService: allowTranscription,
        allowCloudStorage: allowCloud,
      });
      await refresh();
    } catch (failure) {
      error = failureMessage(failure);
    } finally {
      busy = false;
    }
  }

  async function deny(): Promise<void> {
    if (busy) return;
    busy = true;
    error = null;
    try {
      await stopAndRegister();
      await setConsent(item.id, { status: "denied" });
      confirmDelete = true;
      await refresh();
    } catch (failure) {
      error = failureMessage(failure);
    } finally {
      busy = false;
    }
  }

  async function stop(): Promise<void> {
    if (busy) return;
    busy = true;
    error = null;
    try {
      await stopAndRegister();
    } catch (failure) {
      error = failureMessage(failure);
    } finally {
      busy = false;
    }
  }

  async function addMarkerNow(): Promise<void> {
    if (busy) return;
    busy = true;
    error = null;
    try {
      const text = markerText.trim() || s.defaultMarkerText;
      await addMarker(item.id, resolveMarkerMs(recorder.elapsedMs, joiningMs), text);
      markerText = "";
      await refresh();
    } catch (failure) {
      error = failureMessage(failure);
    } finally {
      busy = false;
    }
  }

  async function continueInterrupted(): Promise<void> {
    const entry = interrupted;
    if (busy || !entry) return;
    busy = true;
    error = null;
    try {
      const resumed = await resumeInterrupted(entry.path, selectedMicId);
      recPath = resumed.path;
      await setSetting(recKey(), resumed.path).catch(() => {});
      joiningMs = entry.durationMs;
      await setSetting(joinKey(), String(entry.durationMs)).catch(() => {});
      interrupted = null;
      recordedRef = true;
      starting = true;
      startAttemptAt = Date.now();
      trackWhileActive();
      await pollStatus();
    } catch (failure) {
      error = failureMessage(failure);
    } finally {
      busy = false;
    }
  }

  async function togglePlayback(): Promise<void> {
    const el = audioEl;
    if (!el) return;
    error = null;
    try {
      if (playing) {
        el.pause();
        playing = false;
      } else {
        await el.play();
        playing = true;
      }
    } catch (failure) {
      error = failureMessage(failure) || s.audioPlaybackError;
    }
  }

  function onTimeUpdate(): void {
    const el = audioEl;
    if (!el) return;
    const pos = Math.max(0, Math.floor(el.currentTime * 1000));
    currentPosMs = pos;
    if (pos > listenedMs) listenedMs = pos;
  }

  function onPlaybackEnded(): void {
    playing = false;
  }

  async function markHere(): Promise<void> {
    if (busy || !markGate.enabled) return;
    busy = true;
    error = null;
    try {
      const candidate = Math.max(1, currentPosMs);
      await setConsent(item.id, {
        status: "granted",
        endMs: candidate,
        markedLater: true,
        markedBy: markedBy.trim() || defaultMarkerName,
        formula: filledFormula,
        formulaVersion,
        allowTranscriptionService: allowTranscription,
        allowCloudStorage: allowCloud,
        listenedFully: true,
      });
      await refresh();
    } catch (failure) {
      error = failureMessage(failure);
    } finally {
      busy = false;
    }
  }

  async function removeInterview(): Promise<void> {
    if (busy) return;
    busy = true;
    error = null;
    try {
      recordedRef = true;
      await deleteItem(item.id);
      goBatch();
    } catch (failure) {
      recordedRef = false;
      error = failureMessage(failure);
    } finally {
      busy = false;
    }
  }

  async function init(): Promise<void> {
    loading = true;
    error = null;
    try {
      const [formula, version, defaults, batches, savedPath, savedJoin, report, list] =
        await Promise.all([
          getSetting("consent.formula").catch(() => null),
          getSetting("consent.formula_version").catch(() => null),
          getSetting("ficha.defaults").catch(() => null),
          listBatches().catch(() => []),
          getSetting(recKey()).catch(() => null),
          getSetting(joinKey()).catch(() => null),
          recoveryReport().catch(() => ({ reports: [] })),
          listRecordings().catch(() => []),
        ]);
      formulaTemplate = formula ?? "";
      formulaFromSettings = (formula ?? "").trim().length > 0;
      const parsed = Number.parseInt(version ?? "1", 10);
      formulaVersion = Number.isFinite(parsed) && parsed >= 1 ? parsed : 1;
      defaultsJson = defaults ?? "{}";
      batchName = batches.find((batch) => batch.id === item.batchId)?.name ?? "";
      recPath = savedPath && savedPath.length > 0 ? savedPath : null;
      // A resumed recording is still listed as interrupted until it stops;
      // while the recorder is live, show the recording controls instead of
      // offering «Continuar» again (which fails with «Ya hay una grabación
      // activa»).
      const liveNow = await recordingStatus().catch(() => null);
      const recorderActive =
        liveNow !== null && (liveNow.state === "recording" || liveNow.state === "paused");
      const entry = recorderActive
        ? null
        : matchInterruptedReport(report.reports ?? [], recPath);
      interrupted = entry;
      if (entry) recordedRef = true;
      const joinMs = Number.parseInt(savedJoin ?? "", 10);
      if (Number.isFinite(joinMs) && joinMs >= 0) joiningMs = joinMs;
      // T7 S5c mic list + remembered pick (built-in preselected). Empty
      // on desktop/vite dev keeps the step exactly as today.
      try {
        const [micList, savedMic] = await Promise.all([
          listInputDevices().catch(() => []),
          getSetting(INPUT_DEVICE_SETTING_KEY).catch(() => null),
        ]);
        inputs = Array.isArray(micList) ? micList : [];
        selectedMicId = resolveSelectedInput(inputs, savedMic);
      } catch {
        inputs = [];
        selectedMicId = null;
      }
      if (audioFile) {
        recordedRef = true;
        if (recPath) {
          try {
            audioSrc = convertFileSrc(recPath);
          } catch {
            audioSrc = null;
          }
        }
      }
      if (consent && consent.status !== "pending") recordedRef = true;
      // Crash recovery (PLAN «Consentimiento oral» 5): a granted interview
      // whose recovered audio lost the consent segment goes back to pending.
      if (
        entry &&
        consent?.status === "granted" &&
        consent.endMs !== null &&
        consent.endMs !== undefined &&
        entry.durationMs < consent.endMs
      ) {
        await setConsent(item.id, {
          status: "pending",
          recoveredDurationMs: entry.durationMs,
        });
        downgraded = true;
        await refresh();
      }
      if (!audioFile && !entry) {
        // S5a M1: the auto-stop happened while this screen was gone. Adopt
        // the finished-but-unregistered file like a normal stop, once; the
        // low-space message shows only for a low_space stop.
        const adoptable = findAdoptableFinished(recPath, list, liveNow?.path ?? null);
        // T12: the adopted duration is the listing's measured ADTS frame
        // scan (audio itself, never a fabricated 1 ms). Unknown/0 stays
        // for recovery with nothing shown.
        const adoptableDurationMs = Math.floor(adoptable?.durationMs ?? 0);
        if (adoptable && recPath && adoptableDurationMs >= 1) {
          try {
            await registerCurrentAudio(recPath, adoptableDurationMs);
            recordedRef = true;
            await refresh();
            if (adoptable.stopReason === STOP_REASON_LOW_SPACE) {
              error =
                stopReasonMessage(adoptable.stopReason, getLang()) ??
                "Se detuvo la grabación por falta de espacio";
            }
          } catch (failure) {
            if (!isCancelled(failure)) error = failureMessage(failure);
          }
        }
        try {
          const live = await recordingStatus();
          recorder = live;
          if (live.state === "recording" || live.state === "paused") {
            recordedRef = true;
            // A restart opens onto the interrupted pause with no
            // transition to observe: sync the session marks once.
            await maybeMarkInterruption({ state: "idle" }, live);
            await syncMissingInterruptionMarkers(live.interruptionMarks ?? [], joiningMs);
            trackWhileActive();
          }
        } catch (failure) {
          if (!isCancelled(failure)) error = failureMessage(failure);
        }
      }
    } catch (failure) {
      if (!isCancelled(failure)) error = failureMessage(failure);
    } finally {
      loading = false;
    }
  }

  onMount(() => {
    void init();
  });

  onDestroy(() => {
    stopTimers();
    // L5: leaving before recording anything deletes the empty interview.
    if (!recordedRef && !audioFile && consent?.status === "pending") {
      void deleteItem(item.id).catch(() => {});
    }
  });
</script>

<div class="interview">
  <p class="meta">
    {resolveItemTitle(item.itemType, null, lang)} · {s.revisionLabel} {item.revision} ·
    {formatItemDate(item.capturedAt)}
  </p>
  {#if loading}
    <p>{s.loading}</p>
  {:else}
    {#if error}
      <p class="error" role="alert">{error}</p>
    {/if}
    {#if downgraded}
      <p class="notice" role="status">{s.consentDowngraded}</p>
    {/if}

    {#if isDenied}
      <section aria-label={s.consentTitle}>
        <h3>{s.consentTitle}: {s.denyConsent}</h3>
        <p>{s.deniedLocked}</p>
        <p role="note">{s.travelWarning}</p>
        {#if audioFile}
          <p>{s.audioLabel}: {formatMarkerMs(audioFile?.durationMs ?? 0)}</p>
        {/if}
        {#if confirmDelete}
          <p>{s.deleteRecordingQuestion}</p>
          <div class="buttons">
            <button onclick={() => void removeInterview()} disabled={busy}>{s.confirmDelete}</button>
            <button
              onclick={() => {
                confirmDelete = false;
              }}
              disabled={busy}>{s.keepLocked}</button
            >
          </div>
        {:else}
          <div class="buttons">
            <button
              onclick={() => {
                confirmDelete = true;
              }}
              disabled={busy}>{s.deleteInterview}</button
            >
          </div>
        {/if}
      </section>
    {:else if !hasAudio}
      {#if interrupted}
        <section aria-label={s.consentTitle}>
          <p class="notice" role="status">{interruptedLabel(interrupted.durationMs, lang)}</p>
          <p>{s.resumeJoinsNote}</p>
          <div class="buttons">
            <button onclick={() => void continueInterrupted()} disabled={busy}>
              {s.continueRecording}
            </button>
          </div>
        </section>
      {/if}

      {#if recorder.state === "recording" || recorder.state === "paused" || starting}
        <section aria-label={s.recordInterview}>
          <p class="state">{stateLabel(recorder.state, starting, lang)} · {formatClock(recorder.elapsedMs)}</p>
          {#if hasLowSpaceWarning(recorder.estimatedMinutesLeft)}
            <p class="notice" role="status">
              {lowSpaceWarningText(recorder.estimatedMinutesLeft ?? 0, lang)}
            </p>
          {/if}
          {#if interruptionNote}
            <p class="notice" role="status">{interruptionNote}</p>
          {/if}
          {#if inputFallbackNote}
            <p class="notice" role="status">{inputFallbackNote}</p>
          {/if}
          {#if inputChangedNote}
            <p class="notice" role="status">{inputChangedNote}</p>
          {/if}
          <div class="meter" aria-label={s.levelLabel}>
            <div class="meter-fill" style={`width: ${Math.round(level * 100)}%`}></div>
          </div>
          <div class="buttons">
            {#if recorder.state === "recording"}
              <button onclick={() => void pause()} disabled={busy || starting}>{s.pauseRecording}</button>
            {:else if recorder.state === "paused"}
              {#if !isResumeBlockedByCall(recorder)}
                <button onclick={() => void resume()} disabled={busy || starting}>{s.resumeRecording}</button>
              {/if}
            {/if}
            <button onclick={() => void stop()} disabled={busy || starting}>{s.stopRecording}</button>
          </div>
          <div class="buttons">
            <input
              type="text"
              bind:value={markerText}
              placeholder={s.markerTextPlaceholder}
              maxlength={500}
              disabled={busy}
            />
            <button onclick={() => void addMarkerNow()} disabled={busy || starting}>{s.addMarker}</button>
          </div>
          {#if consent?.status === "pending"}
            <div class="buttons">
              <button onclick={() => void grantDuringRecording()} disabled={busy || starting}>
                {s.consentRecorded}
              </button>
              <button onclick={() => void deny()} disabled={busy || starting}>{s.denyConsent}</button>
            </div>
          {:else}
            <p>
              {s.consentGrantedNote} {formatClock(consent?.endMs ?? 0)}
              {#if consent?.markedLater} · {s.markedLaterBadge}{/if}
            </p>
          {/if}
        </section>
      {:else if !interrupted}
        <section aria-label={s.interviewPrevia}>
          <h3>{s.interviewPrevia}</h3>
          <FichaForm item={item} itemType="interview" onSaved={() => void refresh()} />
        </section>
        {#if showMicSelector}
          <section aria-label={s.micLabel}>
            <h3>{s.micLabel}</h3>
            <label>
              {s.micLabel}
              <select
                value={selectedMicId ?? ""}
                disabled={busy || starting}
                onchange={async (event) => {
                  const next = (event.currentTarget as HTMLSelectElement).value || null;
                  selectedMicId = next;
                  try {
                    await setSetting(INPUT_DEVICE_SETTING_KEY, next ?? "");
                  } catch {
                    // The pick still applies to this recording.
                  }
                }}
              >
                <option value="">{micBuiltinLabel}</option>
                {#each inputs.filter((entry) => entry.type !== "builtin") as entry (entry.id)}
                  <option value={entry.id}>{entry.name}</option>
                {/each}
              </select>
            </label>
          </section>
        {/if}
        <section aria-label={s.consentTitle}>
          <h3>{s.consentTitle}</h3>
          {#if !formulaFromSettings}
            <p class="hint">{s.consentFormulaMissing}</p>
          {/if}
          <blockquote>{filledFormula}</blockquote>
          <label class="toggle">
            <input type="checkbox" bind:checked={allowTranscription} disabled={busy} />
            {s.consentAllowTranscription}
          </label>
          <label class="toggle">
            <input type="checkbox" bind:checked={allowCloud} disabled={busy} />
            {s.consentAllowCloud}
          </label>
          <div class="buttons">
            <button onclick={() => void beginRecording()} disabled={busy}>{s.recordInterview}</button>
          </div>
        </section>
      {/if}
    {:else}
      <section aria-label={s.audioLabel}>
        <h3>{s.audioLabel}: {formatMarkerMs(audioFile?.durationMs ?? 0)}</h3>
        {#if consent?.status === "pending"}
          <h4>{s.markLaterTitle}</h4>
          <p>{s.markLaterHelp}</p>
          {#if audioSrc}
            <audio
              bind:this={audioEl}
              src={audioSrc}
              preload="metadata"
              ontimeupdate={onTimeUpdate}
              onended={onPlaybackEnded}
            ></audio>
            <div class="buttons">
              <button onclick={() => void togglePlayback()} disabled={busy}>
                {playing ? s.pausePlayback : s.playConsent}
              </button>
            </div>
            <p>{s.elapsedLabel}: {formatClock(currentPosMs)}</p>
          {:else}
            <p class="error" role="alert">{s.audioPlaybackError}</p>
          {/if}
          <label class="toggle">
            <input type="checkbox" bind:checked={allowTranscription} disabled={busy} />
            {s.consentAllowTranscription}
          </label>
          <label class="toggle">
            <input type="checkbox" bind:checked={allowCloud} disabled={busy} />
            {s.consentAllowCloud}
          </label>
          <label>
            {s.markedByLabel} ({defaultMarkerName})
            <input
              type="text"
              bind:value={markedBy}
              placeholder={s.markedByPlaceholder}
              maxlength={200}
              disabled={busy}
            />
          </label>
          <div class="buttons">
            <button onclick={() => void markHere()} disabled={busy || !markGate.enabled}>
              {s.markHere}
            </button>
          </div>
        {:else}
          <p>
            {s.consentRecorded} · {s.consentGrantedNote} {formatMarkerMs(consent?.endMs ?? 0)}
            {#if consent?.markedLater} · {s.markedLaterBadge}{/if}
          </p>
          <p>
            {#if consent?.allowTranscriptionService}{s.permissionTranscriptionOn}{:else}{s.permissionTranscriptionOff}{/if}
            ·
            {#if consent?.allowCloudStorage}{s.permissionCloudOn}{:else}{s.permissionCloudOff}{/if}
          </p>
          {#if consent?.markedLater && consent?.markedBy}
            <p>{s.markedByNote}: {consent.markedBy}</p>
          {/if}
        {/if}
      </section>
      <section aria-label={s.markersTitle}>
        <h3>{s.markersTitle}</h3>
        {#if item.markers.length === 0}
          <p>{s.noMarkers}</p>
        {:else}
          <ul>
            {#each item.markers as marker (marker.id)}
              <li>{formatMarkerMs(marker.ms)} · {marker.text}</li>
            {/each}
          </ul>
        {/if}
      </section>
      <section aria-label={s.interviewFinal}>
        <h3>{s.interviewFinal}</h3>
        <FichaForm item={item} itemType="interview" onSaved={() => void refresh()} />
      </section>
      <ItemDelete
        itemId={item.id}
        revision={item.revision}
        batchId={item.batchId}
        label={s.deleteInterview}
        onDeleted={goBatch}
      />
    {/if}
  {/if}
</div>

<style>
  .interview {
    display: flex;
    flex-direction: column;
    gap: 0.5rem;
  }

  .meta {
    margin: 0;
    color: #555;
  }

  h3,
  h4 {
    margin: 0.5rem 0 0;
  }

  .buttons {
    display: flex;
    flex-wrap: wrap;
    gap: 0.5rem;
    margin-top: 0.5rem;
  }

  button {
    padding: 0.5rem 1rem;
    font-size: 1rem;
  }

  input[type="text"] {
    padding: 0.5rem;
    font-size: 1rem;
    flex: 1 1 10rem;
  }

  label {
    display: flex;
    flex-direction: column;
    gap: 0.25rem;
    margin-top: 0.5rem;
  }

  .toggle {
    flex-direction: row;
    align-items: center;
    gap: 0.5rem;
  }

  .toggle input {
    width: 1.25rem;
    height: 1.25rem;
  }

  blockquote {
    margin: 0.5rem 0;
    padding: 0.5rem 0.75rem;
    border-left: 3px solid #888;
    /* Follow the app's dark theme: a light background with the inherited
       light text made the formula unreadable. */
    background: rgba(255, 255, 255, 0.08);
    color: inherit;
    white-space: pre-wrap;
  }

  .error {
    color: #ff7a7a;
  }

  .notice {
    color: #7ab8ff;
    font-weight: bold;
  }

  .hint {
    font-size: 0.85rem;
    color: #555;
  }

  .state {
    font-size: 1.25rem;
    font-weight: bold;
    margin: 0;
  }

  .meter {
    height: 1rem;
    background: #ddd;
    border-radius: 0.5rem;
    overflow: hidden;
  }

  .meter-fill {
    height: 100%;
    background: #1b6b2f;
    transition: width 0.2s linear;
  }

  ul {
    margin: 0.5rem 0;
    padding-left: 1.25rem;
  }

  audio {
    width: 100%;
    margin-top: 0.5rem;
  }
</style>
