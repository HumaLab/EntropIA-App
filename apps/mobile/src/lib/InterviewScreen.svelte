<script lang="ts">
  import { onDestroy, untrack } from "svelte";
  import { createAudioSrcTracker, shouldShowInterviewPlayer } from "./interview-audio";
  import {
    listInputDevices,
    listRecordings,
    openAppSettings,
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
  import MoveItemSheet from "./MoveItemSheet.svelte";
  import TranscriptPanel from "./TranscriptPanel.svelte";
  import Icon from "./ui/Icon.svelte";
  import { currentStrings, getLang, lang, stringsFor } from "./i18n";
  import { friendlyBackendError } from "./errors";
  import {
    defaultConsentFormula,
    LEVEL_POLL_MS,
    defaultInterviewerName,
    fillConsentFormula,
    hasUnreplacedBrackets,
    formatMarkerMs,
    interviewRecordingKey,
    markLaterGate,
    matchInterruptedReport,
    normalizeLevel,
    type InterruptedReport,
  } from "./interview";
  import { recordingStartDateUpdate } from "./defaults";
  import { formatItemDate, isCancelled, itemTypeLabel } from "./items";
  import {
    INPUT_DEVICE_SETTING_KEY,
    STOP_REASON_LOW_SPACE,
    findAdoptableFinished,
    foreignLiveTransition,
    mayRegisterRecording,
    formatClock,
    hasLowSpaceWarning,
    inputChangedMessage,
    inputFallbackMessage,
    interruptedLabel,
    interruptionBanner,
    interruptionMarkerText,
    isMicDeniedFailure,
    isResumeBlockedByCall,
    lowSpaceWarningText,
    waveformBars,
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
    repairInterviewAudio,
    setConsent,
    setSetting,
    updateFicha,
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
  // F1 (settings button): opening the system settings page from the
  // mic-denied banner; a rejection shows a short friendly error under
  // the buttons instead of failing silently.
  let settingsOpening = $state(false);
  let settingsOpenError = $state<string | null>(null);
  /** True when the start error is a mic-denied one (either language). */
  const micDenied = $derived(error !== null && isMicDeniedFailure(error));

  // Ajustes + batch context for the formula and defaults.
  let formulaTemplate = $state("");
  let formulaVersion = $state(1);
  let defaultsJson = $state("{}");
  let batchName = $state("");
  let formulaFromSettings = $state(true);
  let recPath = $state<string | null>(null);
  let interrupted = $state<InterruptedReport | null>(null);
  let downgraded = $state(false);
  // T32 S7: the screen is bound to one interview. App.svelte mounts it
  // with the still-stale previous item while the new detail loads, so
  // per-interview state must reset and init must re-run on every id
  // change — otherwise the previous interview's path/audio leaks into
  // the new one (S22 0.1.20: a new interview opened with the previous
  // audio adopted and no way to record).
  let loadedId = $state<string | null>(null);
  let initToken = 0;
  let repaired = $state(false);
  let repairConflict = $state(false);
  // T32 S6 (JD-A-005): another interview's recording is live; this
  // screen never binds pause/stop/markers to it.
  let foreignLive = $state(false);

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
  // R10 S10 overflow: the move sheet lists every batch but the current one.
  let moveOpen = $state(false);

  // Resume join point, mirrored into the store markers on stop.
  let joiningMs = $state<number | null>(null);

  // T7 S5c external mic pick (pre-recording step only). Null = built-in,
  // which keeps the default path with no setPreferredDevice call.
  let inputs = $state<InputDevice[]>([]);
  let selectedMicId = $state<string | null>(null);

  const showMicSelector = $derived(shouldShowInputSelector(inputs));
  const micBuiltinLabel = $derived(s.micBuiltin);

  // R3 display-only: waveform heights from the existing level polls.
  const bars = $derived(waveformBars(level));

  // R3 display-only: current input for the mic chip (live state wins,
  // then the pre-recording pick, then the built-in mic).
  const activeMic = $derived.by(() => {
    if (recorder.inputDevice?.name) {
      return {
        name: recorder.inputDevice.name,
        bt: recorder.inputDevice.type === "bluetooth",
      };
    }
    if (selectedMicId) {
      const found = inputs.find((entry) => entry.id === selectedMicId);
      if (found) return { name: found.name, bt: found.type === "bluetooth" };
    }
    return { name: s.micBuiltin, bt: false };
  });
  const inputFallbackNote = $derived(
    recorder.inputFallback ? inputFallbackMessage(lang) : null,
  );
  const inputChangedNote = $derived(
    recorder.inputChanged ? inputChangedMessage(lang) : null,
  );

  // Marked-later playback (no seeking: reaching a point proves it was heard).
  let audioEl = $state<HTMLAudioElement | null>(null);
  let audioSrc = $state<string | null>(null);
  let audioPending = $state(false);
  let listenedMs = $state(0);
  let currentPosMs = $state(0);
  let playing = $state(false);
  let markedBy = $state("");
  // Granted-branch player: the transcript viewer seeks here and
  // highlights the segment under this position.
  let playerEl = $state<HTMLAudioElement | null>(null);
  let playerPosMs = $state(0);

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
    fillConsentFormula(
      formulaFromSettings && formulaTemplate ? formulaTemplate : defaultConsentFormula(getLang()),
      {
        interviewee: intervieweeName,
        project: batchName,
        date: todayLabel,
      },
      getLang(),
    ),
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

  /** T32 S6 (JD-A-005): status-only poll while another interview records. */
  function trackStatusOnly(): void {
    if (statusTimer !== null && levelTimer === null) return;
    stopTimers();
    statusTimer = window.setInterval(() => void pollStatus(), 1000);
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
      text: interruptionMarkerText(lang),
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
          stringsFor(getLang()).lowSpaceStopped;
        await refresh().catch(() => {});
        return;
      }
      // T32 S6 (JD-A-005): a live recording that is not this
      // interview's claim is never bound here (no controls, no markers);
      // a status-only poll notices when it ends and re-enables Start.
      const wasForeign = foreignLive;
      const step = foreignLiveTransition(wasForeign, next, recPath);
      foreignLive = step.foreignLive;
      if (!step.bind) {
        starting = false;
        startAttemptAt = null;
        recorder = { state: "idle", elapsedMs: 0, sizeBytes: 0 };
        level = 0;
        if (step.poll === "status") trackStatusOnly();
        else stopTimers();
        return;
      }
      if (wasForeign && step.poll === "active") trackWhileActive();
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

  /**
   * T32 S6: a finished recording is registered ONLY into `ownerId`, the
   * item snapshotted before any await (JD-A-001), and only when that
   * item's claim names the file — or, while this screen is still bound
   * to the owner (`gen` unchanged), the path this screen started. The
   * current `item.id` is never re-read for the write. Otherwise the file
   * stays on disk for its owner.
   */
  async function registerCurrentAudio(
    ownerId: string,
    gen: number,
    path: string,
    durationMs: number,
  ): Promise<void> {
    const bound = (): boolean => gen === initToken && item.id === ownerId;
    const screenRecPath = bound() ? recPath : null;
    const ownerClaim = await getSetting(interviewRecordingKey(ownerId)).catch(() => null);
    if (!mayRegisterRecording({ path, ownerClaim, ownerIsCurrent: bound(), screenRecPath })) {
      throw new Error("recording belongs to another interview");
    }
    await registerFile(ownerId, "audio", path, undefined, Math.max(1, Math.floor(durationMs)));
    if (bound()) recPath = path;
    if (ownerClaim !== path) {
      await setSetting(interviewRecordingKey(ownerId), path).catch(() => {});
    }
  }

  /** Stop the recorder and register the audio; falls back to the kept file. */
  async function stopAndRegister(): Promise<void> {
    // T32 S6: the owner is the item this screen showed when the stop
    // began; a swap during the awaits never redirects the registration
    // or the marker sync to the newly shown item.
    const ownerId = item.id;
    const gen = initToken;
    const bound = (): boolean => gen === initToken && item.id === ownerId;
    try {
      const stopped = await stopRecording();
      await registerCurrentAudio(ownerId, gen, stopped.path, stopped.durationMs);
    } catch (failure) {
      if (!bound()) throw failure;
      const recovered = await recoverStoppedFile();
      if (!recovered) throw failure;
      error = failureMessage(failure);
      await registerCurrentAudio(ownerId, gen, recovered.path, recovered.durationMs);
    }
    if (!bound()) return;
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
        await addMarker(item.id, joiningMs, stringsFor(getLang()).joinMark);
      } catch (failure) {
        error = failureMessage(failure);
      }
      joiningMs = null;
      await setSetting(joinKey(), "").catch(() => {});
    }
    await pollStatus().catch(() => {});
    await refresh();
  }

  /**
   * S6b one-shot: the ficha date is the recording date/time. When the
   * first recording actually starts, move the creation default to the
   * real start unless the user already edited the date.
   */
  async function refreshRecordingDate(startedAt: Date): Promise<void> {
    const meta =
      typeof item.metadata === "object" && item.metadata !== null
        ? (item.metadata as Record<string, unknown>)
        : {};
    const currentDate = typeof meta.date === "string" ? meta.date : "";
    const next = recordingStartDateUpdate(currentDate, item.capturedAt, startedAt);
    if (next === null) return;
    await updateFicha(item.id, JSON.stringify({ ...meta, date: next }));
    await refresh();
  }

  async function beginRecording(): Promise<void> {
    if (busy || starting) return;
    busy = true;
    error = null;
    settingsOpenError = null;
    try {
      const startedAt = new Date();
      const started = await startRecording(getLang(), selectedMicId);
      recPath = started.path;
      await setSetting(recKey(), started.path).catch(() => {});
      recordedRef = true;
      starting = true;
      startAttemptAt = Date.now();
      trackWhileActive();
      await pollStatus();
      // A failed date refresh never stops the running recording.
      try {
        await refreshRecordingDate(startedAt);
      } catch (failure) {
        error = failureMessage(failure);
      }
    } catch (failure) {
      if (!isCancelled(failure)) error = failureMessage(failure) || s.recordingStartError;
    } finally {
      busy = false;
    }
  }

  /**
   * F1 (settings button): opens the app's page in the system
   * settings from the mic-denied banner. A rejection (older native,
   * no handler) shows a short friendly error under the buttons; the
   * retry stays available.
   */
  async function openSystemSettings(): Promise<void> {
    if (settingsOpening) return;
    settingsOpening = true;
    settingsOpenError = null;
    try {
      await openAppSettings();
    } catch (failure) {
      settingsOpenError = failureMessage(failure);
    } finally {
      settingsOpening = false;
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

  /** Transcript tap: take the granted-branch player to that moment. */
  function onPlayerTimeUpdate(): void {
    const el = playerEl;
    if (!el) return;
    playerPosMs = Math.max(0, Math.floor(el.currentTime * 1000));
  }

  function seekPlayer(ms: number): void {
    const el = playerEl;
    if (!el) return;
    try {
      el.currentTime = Math.max(0, ms / 1000);
      playerPosMs = Math.max(0, Math.floor(ms));
    } catch (failure) {
      if (!isCancelled(failure)) error = failureMessage(failure);
    }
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

  /** Per-interview reset for the T32 id-bound screen: no path, audio,
   * poll or consent choice leaks from the previous interview. Global
   * picks (formula, mic device) are re-read by init. */
  function resetInterviewState(): void {
    loading = true;
    error = null;
    busy = false;
    starting = false;
    startAttemptAt = null;
    recPath = null;
    interrupted = null;
    joiningMs = null;
    downgraded = false;
    repaired = false;
    repairConflict = false;
    foreignLive = false;
    recorder = { state: "idle", elapsedMs: 0, sizeBytes: 0 };
    level = 0;
    listenedMs = 0;
    currentPosMs = 0;
    playing = false;
    playerPosMs = 0;
    markedBy = "";
    markerText = "";
    recordedRef = false;
    allowTranscription = false;
    allowCloud = false;
    confirmDelete = false;
    moveOpen = false;
    addedInterruptionMs = [];
    inputs = [];
  }

  // T32 S7: re-run init for every interview id (mount + swaps while the
  // stale previous item is still mounted). The token aborts a superseded
  // init before any store write, so a late response can never register
  // the previous interview's file into the new one.
  $effect(() => {
    const id = item.id;
    if (id === loadedId) return;
    stopTimers();
    resetInterviewState();
    loadedId = id;
    const token = ++initToken;
    untrack(() => void init(id, token));
  });

  // T32 S6 (JD-A-002 / JD-A-011 / JD-B-003): the player source follows
  // this item's own audio row. A stop or adoption registers the row on
  // the same id (init does not re-run), so the source is re-resolved on
  // every (id, row) change; a superseded resolution never lands.
  const audioTracker = createAudioSrcTracker();
  $effect(() => {
    const id = item.id;
    const rel = audioFile?.relPath ?? null;
    untrack(() => {
      void audioTracker.update(
        id,
        rel,
        () => item.id === id && (audioFile?.relPath ?? null) === rel,
        (src, pending) => {
          audioSrc = src;
          audioPending = pending;
          if (src === null) {
            playing = false;
            listenedMs = 0;
            currentPosMs = 0;
            playerPosMs = 0;
          }
        },
      );
    });
  });

  async function init(snapshotId: string, token: number, runRepair = true): Promise<void> {
    loading = true;
    error = null;
    const snapshotKey = interviewRecordingKey(snapshotId);
    const snapshotJoinKey = `interview.join.${snapshotId}`;
    // A superseded init (item swapped mid-load) must not write anything.
    const alive = (): boolean => token === initToken && item.id === snapshotId;
    try {
      const [formula, version, defaults, batches, savedPath, savedJoin, report, list] =
        await Promise.all([
          getSetting("consent.formula").catch(() => null),
          getSetting("consent.formula_version").catch(() => null),
          getSetting("ficha.defaults").catch(() => null),
          listBatches().catch(() => []),
          getSetting(snapshotKey).catch(() => null),
          getSetting(snapshotJoinKey).catch(() => null),
          recoveryReport().catch(() => ({ reports: [] })),
          listRecordings().catch(() => []),
        ]);
      if (!alive()) return;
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
      if (!alive()) return;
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
        if (!alive()) return;
        inputs = Array.isArray(micList) ? micList : [];
        selectedMicId = resolveSelectedInput(inputs, savedMic);
      } catch {
        if (!alive()) return;
        inputs = [];
        selectedMicId = null;
      }
      if (audioFile && runRepair) {
        recordedRef = true;
        // T32 S6 data repair: the store detaches this item's shared row
        // only when an independent fact (this item was created after the
        // file's last write, and exactly one holder could have recorded
        // it) proves it is not the recorder; it drops only pointers that
        // name the shared file. Bytes are never touched. On a detach the
        // screen re-initializes from the store (its own interrupted
        // recording, if any, stays resumable); ambiguity keeps everything
        // and warns. The player source follows the row (audio effect).
        const repair = await repairInterviewAudio(snapshotId).catch(() => null);
        if (!alive()) return;
        if (repair?.detached) {
          await refresh().catch(() => {});
          if (!alive()) return;
          recPath = null;
          joiningMs = null;
          interrupted = null;
          repaired = true;
          // Awaited so this call's `finally` cannot clear `loading` early.
          return await init(snapshotId, token, false);
        }
        repairConflict = repair !== null && repair.keptBy === null && repair.sharedWith.length > 0;
      } else if (audioFile) {
        recordedRef = true;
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
        if (!alive()) return;
        await setConsent(snapshotId, {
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
            if (!alive()) return;
            await registerCurrentAudio(snapshotId, token, recPath, adoptableDurationMs);
            if (!alive()) return;
            recordedRef = true;
            await refresh();
            if (adoptable.stopReason === STOP_REASON_LOW_SPACE) {
              error =
                stopReasonMessage(adoptable.stopReason, getLang()) ??
                stringsFor(getLang()).lowSpaceStopped;
            }
          } catch (failure) {
            if (!isCancelled(failure)) error = failureMessage(failure);
          }
        }
        try {
          const live = await recordingStatus();
          if (!alive()) return;
          // T32 S6 (JD-A-005): bind only this interview's own live
          // recording; another interview's stays untouchable from here.
          const step = foreignLiveTransition(false, live, recPath);
          foreignLive = step.foreignLive;
          if (step.bind) recorder = live;
          if (step.poll === "status") trackStatusOnly();
          if (step.poll === "active") {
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
      if (token === initToken && item.id === snapshotId) loading = false;
    }
  }

  onDestroy(() => {
    stopTimers();
    // L5: leaving before recording anything deletes the empty interview.
    if (!recordedRef && !audioFile && consent?.status === "pending") {
      void deleteItem(item.id).catch(() => {});
    }
  });
</script>

<div class="iv">
  <p class="meta">
    {itemTypeLabel(item.itemType, lang)} · {formatItemDate(item.capturedAt)}
  </p>
  {#if loading}
    <p class="loading" role="status">{s.loading}</p>
    <div class="skeleton" aria-hidden="true"></div>
  {:else}
    {#if error}
      <div class="banner banner-danger" role="alert">
        <Icon name="warning" size={18} /><span>{error}</span>
      </div>
      {#if micDenied}
        <div class="row-actions">
          <button
            type="button"
            class="btn btn-ghost"
            onclick={() => void beginRecording()}
            disabled={busy || starting}
          >
            {s.retry}
          </button>
          <button
            type="button"
            class="btn btn-secondary"
            onclick={() => void openSystemSettings()}
            disabled={settingsOpening || busy || starting}
          >
            {s.openSystemSettings}
          </button>
        </div>
        {#if settingsOpenError}
          <p class="form-error" role="alert">{settingsOpenError}</p>
        {/if}
      {/if}
    {/if}
    {#if downgraded}
      <div class="banner banner-info" role="status">
        <Icon name="info" size={18} /><span>{s.consentDowngraded}</span>
      </div>
    {/if}
    {#if repaired}
      <div class="banner banner-info" role="status">
        <Icon name="info" size={18} /><span>{s.audioRepaired}</span>
      </div>
    {/if}
    {#if repairConflict}
      <div class="banner banner-warning" role="status">
        <Icon name="warning" size={18} /><span>{s.audioSharedKept}</span>
      </div>
    {/if}
    {#if foreignLive && !hasAudio && !isDenied}
      <div class="banner banner-warning" role="status">
        <Icon name="warning" size={18} /><span>{s.recordingLiveElsewhere}</span>
      </div>
    {/if}

    {#if isDenied}
      <section class="iv-card" aria-label={s.consentTitle}>
        <h3 class="eyebrow">{s.consentTitle}: {s.denyConsent}</h3>
        <div class="banner banner-danger" role="alert">
          <Icon name="warning" size={18} /><span>{s.deniedLocked}</span>
        </div>
        <div class="banner banner-warning" role="note">
          <Icon name="warning" size={18} /><span>{s.travelWarning}</span>
        </div>
        {#if audioFile}
          <p class="meta">{s.audioLabel}: {formatMarkerMs(audioFile?.durationMs ?? 0)}</p>
          {#if shouldShowInterviewPlayer(consent?.status, audioFile !== null)}
            {#if audioSrc}
              <audio src={audioSrc} controls preload="metadata" aria-label={s.listenRecording}></audio>
            {:else if audioPending}
              <p class="hint" role="status">{s.loading}</p>
            {:else}
              <div class="banner banner-danger" role="alert">
                <Icon name="warning" size={18} /><span>{s.audioPlaybackError}</span>
              </div>
            {/if}
          {/if}
        {/if}
        {#if confirmDelete}
          <p><strong>{s.deleteRecordingQuestion}</strong></p>
          <div class="iv-actions">
            <button type="button" class="btn btn-danger" onclick={() => void removeInterview()} disabled={busy}>{s.confirmDelete}</button>
            <button
              type="button"
              class="btn btn-ghost"
              onclick={() => {
                confirmDelete = false;
              }}
              disabled={busy}>{s.keepLocked}</button>
          </div>
        {:else}
          <div class="iv-actions">
            <button
              type="button"
              class="btn btn-ghost"
              onclick={() => {
                confirmDelete = true;
              }}
              disabled={busy}>{s.deleteInterview}</button>
          </div>
        {/if}
      </section>
    {:else if !hasAudio}
      {#if interrupted}
        <section class="iv-card" aria-label={s.consentTitle}>
          <div class="banner banner-info" role="status">
            <Icon name="info" size={18} /><span>{interruptedLabel(interrupted.durationMs, lang)}</span>
          </div>
          <p class="hint">{s.resumeJoinsNote}</p>
          <div class="iv-actions">
            <button type="button" class="btn btn-primary" onclick={() => void continueInterrupted()} disabled={busy}>
              <Icon name="play" size={20} />{s.continueRecording}
            </button>
          </div>
        </section>
      {/if}

      {#if recorder.state === "recording" || recorder.state === "paused" || starting}
        <section class="rec" aria-label={s.recordInterview}>
          <p class="elapsed" aria-live="off">{formatClock(recorder.elapsedMs)}</p>
          <p class="elapsed-sub">
            {#if recorder.state === "recording"}
              <span class="rec-dot" aria-hidden="true">REC</span>
            {/if}
            <span>{stateLabel(recorder.state, starting, lang)}</span>
          </p>
          <div class="wave" role="img" aria-label={s.levelLabel}>
            {#each bars as height, index (index)}
              <i style={`height: ${height}%`}></i>
            {/each}
          </div>
          {#if consent?.status === "granted"}
            <p class="consent ok">
              <Icon name="check" size={16} />
              <span><strong>{s.consentRecorded}</strong> · {s.consentGrantedNote} {formatClock(consent?.endMs ?? 0)}{#if consent?.markedLater} · {s.markedLaterBadge}{/if}</span>
            </p>
          {:else}
            <p class="consent pending">
              <Icon name="info" size={16} />
              <span><strong>{s.consentTitle}</strong> · {allowTranscription ? s.permissionTranscriptionOn : s.permissionTranscriptionOff} · {allowCloud ? s.permissionCloudOn : s.permissionCloudOff}</span>
            </p>
          {/if}
          {#if hasLowSpaceWarning(recorder.estimatedMinutesLeft)}
            <div class="banner banner-warning" role="status">
              <Icon name="warning" size={18} /><span>{lowSpaceWarningText(recorder.estimatedMinutesLeft ?? 0, lang)}</span>
            </div>
          {/if}
          {#if interruptionNote}
            <div class="banner banner-warning" role="status">
              <Icon name="warning" size={18} /><span>{interruptionNote}</span>
              {#if !isResumeBlockedByCall(recorder)}
                <span class="spacer"></span>
                <button type="button" class="btn btn-secondary resume-btn" onclick={() => void resume()} disabled={busy || starting}>{s.resumeRecording}</button>
              {/if}
            </div>
          {/if}
          {#if inputFallbackNote}
            <div class="banner banner-warning" role="status">
              <Icon name="bluetooth" size={18} /><span>{inputFallbackNote}</span>
            </div>
          {/if}
          {#if inputChangedNote}
            <div class="banner banner-warning" role="status">
              <Icon name="bluetooth" size={18} /><span>{inputChangedNote}</span>
            </div>
          {/if}
          <div class="transport">
            {#if recorder.state === "recording"}
              <button type="button" class="tbtn primary" onclick={() => void pause()} disabled={busy || starting} aria-label={s.pauseRecording}><Icon name="pause" size={28} /><span>{s.pauseRecording}</span></button>
            {:else if recorder.state === "paused" && !interruptionNote}
              <button type="button" class="tbtn primary" onclick={() => void resume()} disabled={busy || starting} aria-label={s.resumeRecording}><Icon name="play" size={28} /><span>{s.resumeRecording}</span></button>
            {/if}
            <button type="button" class="tbtn stop" onclick={() => void stop()} disabled={busy || starting} aria-label={s.stopRecording}><Icon name="stop" size={28} /><span>{s.stopRecording}</span></button>
          </div>
          <div class="field mark-field">
            <label class="field-label" for="iv-marker">{s.addMarker}</label>
            <input
              id="iv-marker"
              type="text"
              bind:value={markerText}
              placeholder={s.markerTextPlaceholder}
              maxlength={500}
              disabled={busy}
            />
            <button type="button" class="btn btn-primary markbtn" onclick={() => void addMarkerNow()} disabled={busy || starting}><Icon name="flag" size={20} />{s.markMoment}</button>
          </div>
          {#if item.markers.length > 0}
            <ul class="marks" aria-label={s.markersTitle}>
              {#each item.markers as marker (marker.id)}
                <li><b>{formatMarkerMs(marker.ms)}</b> · {marker.text}</li>
              {/each}
            </ul>
          {/if}
          <p class="micchip">
            <Icon name={activeMic.bt ? "bluetooth" : "interview"} size={18} />
            <span>{s.micLabel}: {activeMic.name}</span>
          </p>
          {#if consent?.status === "pending"}
            <div class="consent-actions">
              <button type="button" class="btn btn-primary" onclick={() => void grantDuringRecording()} disabled={busy || starting}>
                <Icon name="check" size={20} />{s.consentRecorded}
              </button>
              <button type="button" class="btn btn-ghost danger-ghost" onclick={() => void deny()} disabled={busy || starting}>
                <Icon name="close" size={20} />{s.denyConsent}
              </button>
            </div>
          {/if}
        </section>
      {:else if !interrupted}
        <FichaForm item={item} itemType="interview" heading={s.interviewPrevia} onSaved={() => void refresh()} />
        {#if showMicSelector}
          <section class="iv-card" aria-label={s.micLabel}>
            <h3 class="eyebrow">{s.micLabel}</h3>
            <label class="field">
              <span class="field-label">{s.micLabel}</span>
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
        <section class="iv-card" aria-label={s.consentTitle}>
          <h3 class="eyebrow">{s.consentTitle}</h3>
          {#if !formulaFromSettings}
            <p class="hint">{s.consentFormulaMissing}</p>
          {/if}
          <blockquote class="formula">{filledFormula}</blockquote>
          {#if hasUnreplacedBrackets(formulaFromSettings && formulaTemplate ? formulaTemplate : defaultConsentFormula(getLang()))}
            <p class="hint">{s.consentBracketReminder}</p>
          {/if}
          <label class="switch-row">
            <span>{s.consentAllowTranscription}</span>
            <input type="checkbox" class="switch" bind:checked={allowTranscription} disabled={busy} />
          </label>
          <label class="switch-row">
            <span>{s.consentAllowCloud}</span>
            <input type="checkbox" class="switch" bind:checked={allowCloud} disabled={busy} />
          </label>
        </section>
        <div class="thumb-zone">
          <button type="button" class="btn btn-primary" onclick={() => void beginRecording()} disabled={busy || foreignLive}><Icon name="record" size={20} />{s.startRecording}</button>
        </div>
      {/if}
    {:else}
      <section class="iv-card player" aria-label={s.audioLabel}>
        <h3 class="eyebrow">{s.audioLabel} · {formatMarkerMs(audioFile?.durationMs ?? 0)}</h3>
        {#if consent?.status === "pending"}
          <h4 class="player-sub">{s.markLaterTitle}</h4>
          <p class="hint">{s.markLaterHelp}</p>
          {#if audioSrc}
            <audio
              bind:this={audioEl}
              src={audioSrc}
              preload="metadata"
              ontimeupdate={onTimeUpdate}
              onended={onPlaybackEnded}
            ></audio>
            <div class="player-row">
              <button type="button" class="btn btn-primary" onclick={() => void togglePlayback()} disabled={busy}>
                <Icon name={playing ? "pause" : "play"} size={20} />{playing ? s.pausePlayback : s.playConsent}
              </button>
              <p class="elapsed-small">{s.elapsedLabel}: {formatClock(currentPosMs)}</p>
            </div>
          {:else if audioPending}
            <p class="hint" role="status">{s.loading}</p>
          {:else}
            <div class="banner banner-danger" role="alert">
              <Icon name="warning" size={18} /><span>{s.audioPlaybackError}</span>
            </div>
          {/if}
          <label class="switch-row">
            <span>{s.consentAllowTranscription}</span>
            <input type="checkbox" class="switch" bind:checked={allowTranscription} disabled={busy} />
          </label>
          <label class="switch-row">
            <span>{s.consentAllowCloud}</span>
            <input type="checkbox" class="switch" bind:checked={allowCloud} disabled={busy} />
          </label>
          <label class="field">
            <span class="field-label">{s.markedByLabel} ({defaultMarkerName})</span>
            <input
              type="text"
              bind:value={markedBy}
              placeholder={s.markedByPlaceholder}
              maxlength={200}
              disabled={busy}
            />
          </label>
          <div class="thumb-zone">
            <button type="button" class="btn btn-primary" onclick={() => void markHere()} disabled={busy || !markGate.enabled}>
              <Icon name="flag" size={20} />{s.markHere}
            </button>
          </div>
        {:else}
          <div class="banner banner-success" role="status">
            <Icon name="check" size={18} />
            <span>
              {s.consentRecorded} · {s.consentGrantedNote} {formatMarkerMs(consent?.endMs ?? 0)}
              {#if consent?.markedLater} · {s.markedLaterBadge}{/if}
            </span>
          </div>
          <p class="meta">
            {#if consent?.allowTranscriptionService}{s.permissionTranscriptionOn}{:else}{s.permissionTranscriptionOff}{/if}
            ·
            {#if consent?.allowCloudStorage}{s.permissionCloudOn}{:else}{s.permissionCloudOff}{/if}
          </p>
          {#if consent?.markedLater && consent?.markedBy}
            <p class="meta">{s.markedByNote}: {consent.markedBy}</p>
          {/if}
          {#if shouldShowInterviewPlayer(consent?.status, hasAudio)}
            {#if audioSrc}
              <audio
                bind:this={playerEl}
                src={audioSrc}
                controls
                preload="metadata"
                aria-label={s.listenRecording}
                ontimeupdate={onPlayerTimeUpdate}
              ></audio>
            {:else if audioPending}
              <p class="hint" role="status">{s.loading}</p>
            {:else}
              <div class="banner banner-danger" role="alert">
                <Icon name="warning" size={18} /><span>{s.audioPlaybackError}</span>
              </div>
            {/if}
          {/if}
        {/if}
      </section>
      {#if recorder.state !== "recording" && recorder.state !== "paused" && !starting && audioFile}
        {#key item.id}
          <TranscriptPanel
            itemId={item.id}
            audioRelPath={audioFile.relPath}
            positionMs={playerPosMs}
            onSeek={seekPlayer}
          />
        {/key}
      {/if}
      <section class="iv-card" aria-label={s.markersTitle}>
        <h3 class="eyebrow">{s.markersTitle}</h3>
        {#if item.markers.length === 0}
          <p class="empty">{s.noMarkers}</p>
        {:else}
          <ul class="list">
            {#each item.markers as marker (marker.id)}
              <li class="marker-row"><b>{formatMarkerMs(marker.ms)}</b><span>{marker.text}</span></li>
            {/each}
          </ul>
        {/if}
      </section>
      <FichaForm item={item} itemType="interview" heading={s.interviewFinal} onSaved={() => void refresh()} />
      <button
        type="button"
        class="btn btn-ghost capture-btn"
        onclick={() => (moveOpen = !moveOpen)}
        aria-expanded={moveOpen}
        disabled={busy}
      >
        <Icon name="dots" size={20} />{s.moveItem}
      </button>
      {#if moveOpen}
        <MoveItemSheet
          itemId={item.id}
          currentBatchId={item.batchId}
          onMoved={() => {
            moveOpen = false;
            void refresh();
          }}
          onClosed={() => (moveOpen = false)}
        />
      {/if}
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
  .iv {
    display: flex;
    flex-direction: column;
    gap: var(--sp-2);
  }

  .capture-btn {
    width: 100%;
  }

  .iv-card {
    display: flex;
    flex-direction: column;
    gap: var(--sp-2);
    padding: var(--sp-3);
    background: var(--surface);
    border: 1px solid var(--hair);
    border-radius: var(--r12);
  }

  .iv-card .eyebrow {
    margin: 0;
  }

  .iv-actions {
    display: grid;
    gap: var(--sp-2);
    margin-top: var(--sp-1);
  }

  /* ---- recording view (artboard D) ---- */
  .rec {
    display: flex;
    flex-direction: column;
    padding: var(--sp-2) 0;
  }

  .elapsed {
    font-family: var(--serif);
    font-size: var(--fs-xxl);
    text-align: center;
    margin: var(--sp-2) 0 0;
    font-variant-numeric: tabular-nums;
    letter-spacing: 0.02em;
  }

  .elapsed-sub {
    display: flex;
    align-items: center;
    justify-content: center;
    gap: var(--sp-2);
    text-align: center;
    font-size: var(--fs-sm);
    color: var(--muted);
    margin: var(--sp-1) 0 0;
  }

  .rec-dot {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    font-size: var(--fs-xs);
    letter-spacing: var(--tracking-caps);
    text-transform: uppercase;
    color: var(--danger);
    font-weight: 700;
  }

  .rec-dot::before {
    content: "";
    width: 9px;
    height: 9px;
    border-radius: 50%;
    background: var(--danger);
    animation: rec-pulse 1.6s infinite;
  }

  @keyframes rec-pulse {
    0%,
    100% {
      opacity: 1;
    }
    50% {
      opacity: 0.35;
    }
  }

  .wave {
    display: flex;
    align-items: center;
    gap: 3px;
    height: 64px;
    margin: var(--sp-3) var(--sp-5) 0;
    justify-content: center;
  }

  .wave i {
    width: 5px;
    border-radius: 3px;
    background: var(--accent);
    opacity: 0.85;
    min-height: 6px;
    transition: height 0.25s linear;
  }

  .consent {
    display: flex;
    align-items: flex-start;
    gap: var(--sp-2);
    margin: var(--sp-3) 0 0;
    padding: var(--sp-2) var(--sp-3);
    border: 1px solid var(--hair);
    border-left-width: 4px;
    border-radius: var(--r8);
    font-size: var(--fs-sm);
    line-height: var(--lh-body);
  }

  .consent.ok {
    border-color: rgba(121, 195, 159, 0.4);
    border-left-color: var(--success);
    background: rgba(121, 195, 159, 0.07);
  }

  .consent.ok :global(svg) {
    color: var(--success);
    flex: none;
    margin-top: 1px;
  }

  .consent.pending {
    border-color: rgba(134, 174, 244, 0.45);
    border-left-color: var(--info);
    background: rgba(134, 174, 244, 0.08);
  }

  .consent.pending :global(svg) {
    color: var(--info);
    flex: none;
    margin-top: 1px;
  }

  .transport {
    display: flex;
    justify-content: center;
    gap: var(--sp-6);
    margin-top: var(--sp-4);
  }

  .tbtn {
    width: 88px;
    height: 88px;
    min-width: 64px;
    min-height: 64px;
    border-radius: 50%;
    border: 1px solid var(--hair);
    background: var(--raised);
    color: var(--text);
    font-size: var(--fs-xs);
    font-weight: 600;
    cursor: pointer;
    display: flex;
    flex-direction: column;
    align-items: center;
    justify-content: center;
    gap: var(--sp-1);
    padding: 0;
    text-align: center;
    overflow-wrap: anywhere;
  }

  .tbtn:hover:not(:disabled) {
    border-color: var(--accent);
  }

  .tbtn:active:not(:disabled) {
    transform: scale(0.94);
  }

  /* Hierarchy: the pause/resume action is filled, stop stays an
     outline so the destructive-adjacent control never shouts first. */
  .tbtn.primary {
    background: var(--accent);
    border-color: transparent;
    color: #07080c;
  }

  .tbtn.primary:hover:not(:disabled) {
    background: var(--accent-hover);
    border-color: transparent;
  }

  .tbtn.stop {
    border-color: rgba(226, 111, 127, 0.5);
  }

  .mark-field {
    margin-top: var(--sp-3);
  }

  .markbtn {
    width: 100%;
    min-height: 56px;
    border-radius: var(--r12);
    font-size: var(--fs-md);
  }

  .marks {
    list-style: none;
    margin: var(--sp-2) 0 0;
    padding: 0;
    display: flex;
    flex-wrap: wrap;
    gap: var(--sp-2);
  }

  .marks li {
    font-size: var(--fs-sm);
    background: var(--elevated);
    border: 1px solid var(--hair);
    border-radius: var(--rfull);
    padding: var(--sp-2) var(--sp-3);
    color: var(--secondary);
    min-height: var(--touch-min);
    display: inline-flex;
    align-items: center;
    gap: var(--sp-1);
  }

  .marks li b {
    color: var(--text);
    font-variant-numeric: tabular-nums;
  }

  .micchip {
    display: flex;
    align-items: center;
    gap: var(--sp-2);
    margin: var(--sp-3) 0 0;
    padding-top: var(--sp-3);
    border-top: 1px solid var(--hair);
    font-size: var(--fs-sm);
    color: var(--secondary);
  }

  .micchip :global(svg) {
    color: var(--info);
    flex: none;
  }

  .consent-actions {
    display: grid;
    gap: var(--sp-2);
    margin-top: var(--sp-3);
    padding-top: var(--sp-3);
    border-top: 1px solid var(--hair);
  }

  .consent-actions .btn {
    width: 100%;
    min-height: 56px;
    font-size: var(--fs-md);
  }

  .danger-ghost {
    color: var(--danger);
    border-color: rgba(226, 111, 127, 0.5);
  }

  .resume-btn {
    min-height: var(--touch-min);
    flex: none;
  }

  /* ---- pre-recording: readable quote card + switch rows ---- */
  .formula {
    margin: 0;
    padding: var(--sp-3) var(--sp-4);
    border-radius: var(--r8);
    background: var(--raised);
    border: 1px solid var(--hair);
    border-left: 4px solid var(--accent);
    font-family: var(--serif);
    font-size: var(--fs-md);
    line-height: var(--lh-body);
    white-space: pre-wrap;
  }

  .switch-row {
    display: flex;
    flex-direction: row;
    align-items: center;
    justify-content: space-between;
    gap: var(--sp-3);
    min-height: 56px;
    padding: var(--sp-2) var(--sp-1);
    border-top: 1px solid var(--hair);
    font-size: var(--fs-base);
    cursor: pointer;
  }

  .switch-row span {
    flex: 1;
  }

  .switch {
    appearance: none;
    -webkit-appearance: none;
    flex: none;
    width: 56px;
    height: 32px;
    margin: 0;
    padding: 0;
    border-radius: var(--rfull);
    border: 1px solid var(--hair);
    background: var(--elevated);
    position: relative;
    cursor: pointer;
    transition: background-color var(--dur-fast) ease-out;
  }

  .switch::after {
    content: "";
    position: absolute;
    top: 3px;
    left: 3px;
    width: 24px;
    height: 24px;
    border-radius: 50%;
    background: var(--secondary);
    transition: transform var(--dur-fast) ease-out;
  }

  .switch:checked {
    background: var(--accent-soft);
    border-color: var(--accent);
  }

  .switch:checked::after {
    transform: translateX(24px);
    background: var(--accent-hover);
  }

  .switch:disabled {
    opacity: 0.45;
    cursor: default;
  }

  /* ---- post-recording: player + marker rows ---- */
  .player-sub {
    margin: 0;
    font-size: var(--fs-base);
  }

  .player-row {
    display: flex;
    align-items: center;
    gap: var(--sp-3);
    flex-wrap: wrap;
  }

  .elapsed-small {
    margin: 0;
    font-variant-numeric: tabular-nums;
    font-size: var(--fs-base);
    color: var(--secondary);
  }

  .marker-row {
    display: flex;
    align-items: baseline;
    gap: var(--sp-3);
    min-height: var(--touch-min);
    padding: var(--sp-2) var(--sp-1);
  }

  .marker-row b {
    font-variant-numeric: tabular-nums;
    flex: none;
  }

  .marker-row span {
    color: var(--secondary);
    overflow-wrap: anywhere;
  }

  audio {
    width: 100%;
  }
</style>
