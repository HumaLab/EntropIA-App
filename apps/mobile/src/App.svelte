<script lang="ts">
  import { onMount } from "svelte";
  import { getVersion } from "@tauri-apps/api/app";

  // Displayed under the title. Falls back to a placeholder until the
  // Tauri bridge answers (e.g. plain `vite dev` without the shell).
  let appVersion = $state("…");

  onMount(async () => {
    try {
      appVersion = await getVersion();
    } catch {
      appVersion = "dev";
    }
  });
</script>

<main>
  <h1>EntropIA App</h1>
  <p>Prueba técnica (fase 0)</p>
  <p>Versión {appVersion}</p>
</main>

<style>
  main {
    display: flex;
    flex-direction: column;
    align-items: center;
    justify-content: center;
    min-height: 100vh;
    gap: 0.5rem;
    font-family: system-ui, sans-serif;
  }

  h1 {
    font-size: 2rem;
    margin: 0;
  }

  p {
    margin: 0;
    color: #555;
  }
</style>
