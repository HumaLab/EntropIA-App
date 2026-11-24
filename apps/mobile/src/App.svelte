<script lang="ts">
  import { onDestroy, onMount } from "svelte";
  import { getVersion } from "@tauri-apps/api/app";
  import { invoke } from "@tauri-apps/api/core";
  import {
    SLOW_START_NOTE,
    START_LATCH_ERROR,
    beginStart,
    canPause,
    canRecord,
    canResume,
    canStop,
    errorText,
    formatClock,
    handleStartPoll,
    handleStartRejection,
    interruptedLabel,
    resolveStart,
    shouldPoll,
    stateLabel,
    statusErrorText,
    type RecordingStatus,
  } from "./lib/recording-ui";
  import {
    formatLabel,
    formatMegapixels,
    formatResolution,
    gpsLabel,
    methodLabel,
    type PhotoEntry,
  } from "./lib/photo-ui";
  import {
    payloadSummary,
    saveSummary,
    zipSummary,
    type TestPayloadReport,
    type TestSaveReport,
    type TestZipReport,
  } from "./lib/zip-test-ui";

  interface StopResult {
    path: string;
    elapsedMs: number;
    sizeBytes: number;
  }

  interface RecordingEntry {
    name: string;
    sizeBytes: number;
    modifiedMs: number;
    status?: string;
    durationMs?: number;
    discardedBytes?: number;
  }

  // Displayed under the title. Falls back to a placeholder until the
  // Tauri bridge answers (e.g. plain `vite dev` without the shell).
  let appVersion = $state("…");
  let status = $state<RecordingStatus>({ state: "idle", elapsedMs: 0, sizeBytes: 0 });
  let recordings = $state<RecordingEntry[]>([]);
  let photos = $state<PhotoEntry[]>([]);
  let errorMessage = $state<string | null>(null);
  let photoError = $state<string | null>(null);
  let busy = $state(false);
  let photoBusy = $state(false);
  let zipBusy = $state(false);
  let zipMessage = $state<string | null>(null);
  let zipError = $state<string | null>(null);
  // Start lifecycle (see ./lib/recording-ui): set at the tap on «Grabar»
  // and cleared when the service reports back (recording, paused or error).
  // The slow-start timeout counts from the command resolve, not the tap, so
  // a slow first-run permission dialog does not consume it. Past the timeout
  // polling continues and only a non-blocking note shows.
  let starting = $state(false);
  let startResolvedAt = $state<number | null>(null);
  let slowStart = $state(false);
  let pollTimer: number | null = null;
  let serviceError = $derived(statusErrorText(status));

  function formatMegabytes(bytes: number): string {
    return `${(bytes / 1048576).toFixed(1)} MB`;
  }

  async function refreshStatus(): Promise<void> {
    try {
      status = await invoke<RecordingStatus>("plugin:capture|recording_status");
    } catch (error) {
      errorMessage = errorText(error);
    }
  }

  async function refreshRecordings(): Promise<void> {
    try {
      recordings = await invoke<RecordingEntry[]>("plugin:capture|list_recordings");
    } catch (error) {
      errorMessage = errorText(error);
    }
  }

  async function refreshPhotos(): Promise<void> {
    try {
      photos = await invoke<PhotoEntry[]>("plugin:capture|list_photos");
    } catch (error) {
      photoError = errorText(error);
    }
  }

  async function capturePhoto(command: string): Promise<void> {
    if (photoBusy) return;
    photoBusy = true;
    photoError = null;
    try {
      await invoke(command);
    } catch (error) {
      photoError = errorText(error);
    } finally {
      await refreshPhotos();
      photoBusy = false;
    }
  }

  async function deletePhotoEntry(entry: PhotoEntry): Promise<void> {
    if (photoBusy) return;
    photoBusy = true;
    photoError = null;
    try {
      await invoke("plugin:capture|delete_photo", { path: entry.path });
    } catch (error) {
      photoError = errorText(error);
    } finally {
      await refreshPhotos();
      photoBusy = false;
    }
  }

  // Zip (prueba): long operations run on a background thread natively and
  // the invoke resolves when done, so the UI never blocks.
  async function runZipStep(
    progress: string,
    command: string,
    args: Record<string, unknown>,
    summarize: (result: never) => string,
  ): Promise<void> {
    if (zipBusy) return;
    zipBusy = true;
    zipError = null;
    zipMessage = progress;
    try {
      const result = await invoke<never>(command, args);
      zipMessage = summarize(result);
    } catch (error) {
      zipError = errorText(error);
    } finally {
      zipBusy = false;
    }
  }

  function generatePayload(): Promise<void> {
    return runZipStep(
      "Generando datos…",
      "plugin:capture|make_test_payload",
      {},
      (result: TestPayloadReport) => payloadSummary(result),
    );
  }

  function buildZip(): Promise<void> {
    return runZipStep(
      "Armando zip… (tarda varios minutos)",
      "plugin:capture|build_test_zip",
      {},
      (result: TestZipReport) => zipSummary(result),
    );
  }

  function shareZip(): Promise<void> {
    return runZipStep(
      "Abriendo la hoja de compartir…",
      "plugin:capture|share_test_zip",
      {},
      () => "Hoja de compartir abierta. El zip temporal se conserva.",
    );
  }

  function saveZip(): Promise<void> {
    return runZipStep(
      "Elegí la carpeta donde guardar el zip…",
      "plugin:capture|save_test_zip",
      {},
      (result: TestSaveReport) => saveSummary(result),
    );
  }

  function deleteTestData(): Promise<void> {
    return runZipStep(
      "Borrando datos de prueba…",
      "plugin:capture|delete_test_data",
      {},
      () => "Datos de prueba borrados.",
    );
  }

  function startPolling(): void {
    stopPolling();
    pollTimer = window.setInterval(() => {
      void tick();
    }, 1000);
  }

  function stopPolling(): void {
    if (pollTimer !== null) {
      window.clearInterval(pollTimer);
      pollTimer = null;
    }
  }

  async function tick(): Promise<void> {
    await refreshStatus();
    if (starting) {
      const poll = handleStartPoll(status.state, startResolvedAt, Date.now());
      starting = poll.starting;
      if (poll.startTimedOut) {
        // R3-start-latch: the resolved start never left idle. Clear the
        // latch, show the error, and allow retry from «Grabar».
        startResolvedAt = null;
        slowStart = false;
        errorMessage = START_LATCH_ERROR;
        await refreshRecordings();
      } else {
        if (!starting) startResolvedAt = null;
        slowStart = poll.showSlowNote;
      }
    } else {
      slowStart = false;
    }
    syncPolling();
  }

  function syncPolling(): void {
    if (!shouldPoll(status.state, starting)) {
      stopPolling();
    } else if (pollTimer === null) {
      startPolling();
    }
  }

  async function runAction(action: () => Promise<unknown>): Promise<void> {
    if (busy) return;
    busy = true;
    errorMessage = null;
    try {
      await action();
    } catch (error) {
      errorMessage = errorText(error);
    } finally {
      // Always re-read the status, even after a failure: the service may
      // still be recording behind a rejected promise, and the UI must
      // never show «Detenida» while the microphone is recording.
      await refreshStatus();
      if (starting && status.state !== "idle") {
        starting = false;
        startResolvedAt = null;
        slowStart = false;
      }
      syncPolling();
      if (status.state === "idle" && !starting) {
        await refreshRecordings();
      }
      busy = false;
    }
  }

  function startRecording(): Promise<void> {
    if (busy || starting) return Promise.resolve();
    beginRemoteStart();
    // Poll through the permission dialog: the service only reports back
    // after the start command resolves.
    startPolling();
    return runRemoteStart("plugin:capture|start_recording");
  }

  function resumeInterrupted(entry: RecordingEntry): Promise<void> {
    if (busy || starting) return Promise.resolve();
    beginRemoteStart();
    startPolling();
    // The continuation is appended to the same file on stop (S8c).
    return runRemoteStart("plugin:capture|resume_interrupted", { path: entry.name });
  }

  function beginRemoteStart(): void {
    const begun = beginStart();
    starting = begun.starting;
    startResolvedAt = begun.startResolvedAt;
    slowStart = false;
  }

  async function runRemoteStart(command: string, args?: Record<string, unknown>): Promise<void> {
    busy = true;
    errorMessage = null;
    try {
      await invoke(command, args ?? {});
      // The slow-start timeout counts from the resolve, not from the tap.
      startResolvedAt = resolveStart(Date.now()).startResolvedAt;
    } catch (error) {
      // A rejection is final: clear `starting` at once and keep the real
      // message instead of overwriting it with a timeout later.
      const rejected = handleStartRejection(error);
      starting = rejected.starting;
      startResolvedAt = rejected.startResolvedAt;
      slowStart = false;
      errorMessage = rejected.message;
    } finally {
      // Always re-read the status, even after a failure: the service may
      // still be recording behind a rejected promise, and the UI must
      // never show «Detenida» while the microphone is recording.
      await refreshStatus();
      if (starting && status.state !== "idle") {
        starting = false;
        startResolvedAt = null;
        slowStart = false;
      }
      syncPolling();
      if (status.state === "idle" && !starting) {
        await refreshRecordings();
      }
      busy = false;
    }
  }

  function pauseRecording(): Promise<void> {
    return runAction(() => invoke("plugin:capture|pause_recording"));
  }

  function resumeRecording(): Promise<void> {
    return runAction(() => invoke("plugin:capture|resume_recording"));
  }

  function stopRecording(): Promise<void> {
    return runAction(async () => {
      await invoke<StopResult>("plugin:capture|stop_recording");
    });
  }

  onMount(async () => {
    try {
      appVersion = await getVersion();
    } catch {
      appVersion = "dev";
    }
    await refreshStatus();
    await refreshRecordings();
    await refreshPhotos();
    syncPolling();
  });

  onDestroy(() => {
    stopPolling();
  });
</script>

<main>
  <h1>EntropIA App</h1>
  <p>Prueba técnica (fase 0)</p>
  <p>Versión {appVersion}</p>

  <section aria-label="Grabación">
    <h2>Grabación</h2>
    <p>Estado: {stateLabel(status.state, starting)} · {formatClock(status.elapsedMs)}</p>
    <p>Tamaño: {formatMegabytes(status.sizeBytes)}</p>
    {#if status.path}
      <p class="path">{status.path}</p>
    {/if}
    <div class="buttons">
      <button onclick={startRecording} disabled={!canRecord(status.state, busy, starting)}>Grabar</button>
      <button onclick={pauseRecording} disabled={!canPause(status.state, busy)}>Pausar</button>
      <button onclick={resumeRecording} disabled={!canResume(status.state, busy)}>Reanudar</button>
      <button onclick={stopRecording} disabled={!canStop(status.state, busy)}>Detener</button>
    </div>
    {#if slowStart}
      <p>{SLOW_START_NOTE}</p>
    {/if}
    {#if serviceError}
      <p class="error" role="alert">{serviceError}</p>
    {/if}
    {#if errorMessage}
      <p class="error" role="alert">{errorMessage}</p>
    {/if}
    <h3>Archivos</h3>
    {#if recordings.length === 0}
      <p>Todavía no hay grabaciones.</p>
    {:else}
      <ul>
        {#each recordings as entry (entry.name)}
          <li>
            {#if entry.status === "interrupted"}
              {entry.name} · {interruptedLabel(entry.durationMs ?? 0)}
              <button onclick={() => resumeInterrupted(entry)} disabled={busy || starting}>
                Continuar
              </button>
            {:else}
              {entry.name} · {formatMegabytes(entry.sizeBytes)}
            {/if}
          </li>
        {/each}
      </ul>
    {/if}
  </section>

  <section aria-label="Cámara (prueba)">
    <h2>Cámara (prueba)</h2>
    <p>Una foto por método para medir los criterios de S8d.</p>
    <div class="buttons">
      <button
        onclick={() => capturePhoto("plugin:capture|capture_camerax")}
        disabled={photoBusy}
      >
        CameraX
      </button>
      <button
        onclick={() => capturePhoto("plugin:capture|capture_system_camera")}
        disabled={photoBusy}
      >
        Cámara del sistema
      </button>
      <button
        onclick={() => capturePhoto("plugin:capture|capture_mlkit_scanner")}
        disabled={photoBusy}
      >
        Escáner ML Kit
      </button>
    </div>
    {#if photoError}
      <p class="error" role="alert">{photoError}</p>
    {/if}
    <h3>Fotos</h3>
    {#if photos.length === 0}
      <p>Todavía no hay fotos.</p>
    {:else}
      <table>
        <thead>
          <tr>
            <th>Método</th>
            <th>MB</th>
            <th>Resolución</th>
            <th>MP</th>
            <th>Formato</th>
            <th>GPS</th>
            <th></th>
          </tr>
        </thead>
        <tbody>
          {#each photos as photo (photo.path)}
            <tr>
              <td>{methodLabel(photo.method)}</td>
              <td>{formatMegabytes(photo.sizeBytes)}</td>
              <td>{formatResolution(photo.width, photo.height)}</td>
              <td>{formatMegapixels(photo.megapixels)}</td>
              <td>{formatLabel(photo.format)}</td>
              <td>GPS: {gpsLabel(photo.hasGps)}</td>
              <td>
                <button onclick={() => deletePhotoEntry(photo)} disabled={photoBusy}>
                  Borrar
                </button>
              </td>
            </tr>
          {/each}
        </tbody>
      </table>
    {/if}
  </section>

  <section aria-label="Zip (prueba)">
    <h2>Zip (prueba)</h2>
    <p>Zip64 de más de 4 GiB con sha256 por archivo (S8e/S8f). Solo medición, no es la exportación final.</p>
    <div class="buttons">
      <button onclick={generatePayload} disabled={zipBusy}>Generar datos (4,5 GB)</button>
      <button onclick={buildZip} disabled={zipBusy}>Armar zip</button>
      <button onclick={shareZip} disabled={zipBusy}>Compartir</button>
      <button onclick={saveZip} disabled={zipBusy}>Guardar en carpeta</button>
      <button onclick={deleteTestData} disabled={zipBusy}>Borrar datos de prueba</button>
    </div>
    {#if zipMessage}
      <p>{zipMessage}</p>
    {/if}
    {#if zipError}
      <p class="error" role="alert">{zipError}</p>
    {/if}
  </section>
</main>

<style>
  main {
    display: flex;
    flex-direction: column;
    align-items: center;
    min-height: 100vh;
    gap: 0.5rem;
    font-family: system-ui, sans-serif;
    padding-top: calc(1rem + env(safe-area-inset-top));
    padding-right: 1rem;
    padding-bottom: calc(1rem + env(safe-area-inset-bottom));
    padding-left: 1rem;
  }

  h1 {
    font-size: 2rem;
    margin: 0;
  }

  h2 {
    font-size: 1.25rem;
    margin: 1rem 0 0;
  }

  h3 {
    font-size: 1rem;
    margin: 1rem 0 0;
  }

  p {
    margin: 0;
    color: #555;
  }

  section {
    width: min(28rem, 100%);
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

  .error {
    color: #b00020;
  }

  .path {
    font-size: 0.8rem;
    word-break: break-all;
  }

  ul {
    margin: 0.25rem 0;
    padding-left: 1.25rem;
  }

  table {
    width: 100%;
    border-collapse: collapse;
    margin-top: 0.5rem;
    font-size: 0.9rem;
  }

  th,
  td {
    border: 1px solid #ccc;
    padding: 0.25rem 0.5rem;
    text-align: left;
  }
</style>
