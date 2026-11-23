<script lang="ts">
  import { onDestroy, onMount } from "svelte";
  import { getVersion } from "@tauri-apps/api/app";
  import { invoke } from "@tauri-apps/api/core";

  type RecordingState = "idle" | "recording" | "paused";

  interface RecordingStatus {
    state: RecordingState;
    path?: string;
    elapsedMs: number;
    sizeBytes: number;
  }

  interface StopResult {
    path: string;
    elapsedMs: number;
    sizeBytes: number;
  }

  interface RecordingEntry {
    name: string;
    sizeBytes: number;
    modifiedMs: number;
  }

  const STATE_LABEL: Record<RecordingState, string> = {
    idle: "Detenida",
    recording: "Grabando",
    paused: "En pausa",
  };

  // Displayed under the title. Falls back to a placeholder until the
  // Tauri bridge answers (e.g. plain `vite dev` without the shell).
  let appVersion = $state("…");
  let status = $state<RecordingStatus>({ state: "idle", elapsedMs: 0, sizeBytes: 0 });
  let recordings = $state<RecordingEntry[]>([]);
  let errorMessage = $state<string | null>(null);
  let busy = $state(false);
  let pollTimer: number | null = null;

  function formatElapsed(totalMs: number): string {
    const totalSeconds = Math.max(0, Math.floor(totalMs / 1000));
    const hours = Math.floor(totalSeconds / 3600);
    const minutes = Math.floor((totalSeconds % 3600) / 60);
    const seconds = totalSeconds % 60;
    const pad = (value: number) => String(value).padStart(2, "0");
    return `${pad(hours)}:${pad(minutes)}:${pad(seconds)}`;
  }

  function formatMegabytes(bytes: number): string {
    return `${(bytes / 1048576).toFixed(1)} MB`;
  }

  function errorText(error: unknown): string {
    if (typeof error === "string") return error;
    if (error !== null && typeof error === "object" && "message" in error) {
      return String((error as { message: unknown }).message);
    }
    return String(error);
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

  function startPolling(): void {
    stopPolling();
    pollTimer = window.setInterval(() => {
      void refreshStatus();
    }, 1000);
  }

  function stopPolling(): void {
    if (pollTimer !== null) {
      window.clearInterval(pollTimer);
      pollTimer = null;
    }
  }

  function syncPolling(): void {
    if (status.state === "idle") {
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
      await refreshStatus();
      syncPolling();
      if (status.state === "idle") {
        await refreshRecordings();
      }
    } catch (error) {
      errorMessage = errorText(error);
    } finally {
      busy = false;
    }
  }

  function startRecording(): Promise<void> {
    return runAction(() => invoke("plugin:capture|start_recording"));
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
    <p>Estado: {STATE_LABEL[status.state]} · {formatElapsed(status.elapsedMs)}</p>
    <p>Tamaño: {formatMegabytes(status.sizeBytes)}</p>
    {#if status.path}
      <p class="path">{status.path}</p>
    {/if}
    <div class="buttons">
      <button onclick={startRecording} disabled={busy || status.state !== "idle"}>Grabar</button>
      <button onclick={pauseRecording} disabled={busy || status.state !== "recording"}>Pausar</button>
      <button onclick={resumeRecording} disabled={busy || status.state !== "paused"}>Reanudar</button>
      <button onclick={stopRecording} disabled={busy || status.state === "idle"}>Detener</button>
    </div>
    {#if errorMessage}
      <p class="error" role="alert">{errorMessage}</p>
    {/if}
    <h3>Archivos</h3>
    {#if recordings.length === 0}
      <p>Todavía no hay grabaciones.</p>
    {:else}
      <ul>
        {#each recordings as entry (entry.name)}
          <li>{entry.name} · {formatMegabytes(entry.sizeBytes)}</li>
        {/each}
      </ul>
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
    padding: 1rem;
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
</style>
