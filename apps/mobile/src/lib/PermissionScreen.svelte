<!-- I6 S12 reusable denied-permission screen (07 `s-perm-cam/mic/gps`):
  icon, plain-language explanation, «Abrir ajustes del sistema» and back.
  The open uses the same plugin-invoke pattern as the privacy link
  (`open_url`): it tries the native app-settings command and, when the
  native side does not implement it yet, leaves the manual steps on
  screen instead of failing silently. Rendered conditionally where the
  app already shows denied states (batch capture, Settings GPS). -->
<script lang="ts">
  import { invoke } from "@tauri-apps/api/core";
  import { currentStrings } from "./i18n";
  import Icon, { type IconName } from "./ui/Icon.svelte";

  export type PermissionKind = "camera" | "microphone" | "location";

  let {
    kind,
    onBack,
    backLabel,
  }: {
    kind: PermissionKind;
    onBack: () => void;
    backLabel: string;
  } = $props();

  const s = currentStrings();

  let opening = $state(false);
  let openFailed = $state(false);

  const meta: { icon: IconName; title: string; body: string } = $derived(
    kind === "camera"
      ? { icon: "foto", title: s.permCameraTitle, body: s.permCameraBody }
      : kind === "microphone"
        ? { icon: "mic", title: s.permMicTitle, body: s.permMicBody }
        : { icon: "gps", title: s.permLocationTitle, body: s.permLocationBody },
  );
</script>

{#snippet openButton()}
  <button
    type="button"
    class="btn btn-primary block"
    onclick={() => void (async () => {
      if (opening) return;
      opening = true;
      openFailed = false;
      try {
        // No native command yet (see CapturePlugin.openUrl): a future
        // `open_app_settings` lands here with no UI change; until then
        // the manual steps below stay visible.
        await invoke("plugin:capture|open_app_settings");
      } catch {
        openFailed = true;
      } finally {
        opening = false;
      }
    })()}
    disabled={opening}
  >
    {s.openSystemSettings}
  </button>
{/snippet}

<div class="perm">
  <div class="perm-art" aria-hidden="true">
    <Icon name={meta.icon} size={44} />
  </div>
  <h3>{meta.title}</h3>
  <p class="perm-sub">{s.permBlockedSub}</p>
  <p>{meta.body}</p>
  {@render openButton()}
  {#if openFailed}
    <p class="hint" role="status">{s.systemSettingsHint}</p>
  {/if}
  <button type="button" class="btn btn-ghost block" onclick={onBack}>
    {backLabel}
  </button>
</div>

<style>
  .perm {
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: var(--sp-3);
    padding: var(--sp-6) var(--sp-2);
    text-align: center;
  }

  .perm-art {
    color: var(--accent);
  }

  .perm h3 {
    font-size: var(--fs-md);
  }

  .perm-sub {
    color: var(--muted);
    font-size: var(--fs-sm);
  }

  .perm p {
    max-width: 28rem;
  }
</style>
