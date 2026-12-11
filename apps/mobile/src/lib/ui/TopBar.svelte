<!-- Sticky safe-area header: back button + title + optional subtitle +
  optional actions snippet. Usage:
  <TopBar backHref={…} backLabel={s.back} title={…} subtitle={…} /> -->
<script lang="ts">
  import type { Snippet } from "svelte";
  import Icon from "./Icon.svelte";

  let {
    title,
    subtitle = "",
    backHref = "",
    backLabel = "Volver",
    onBack,
    actions,
  }: {
    title: string;
    subtitle?: string;
    backHref?: string;
    backLabel?: string;
    onBack?: () => void;
    actions?: Snippet;
  } = $props();
</script>

<header class="topbar">
  {#if onBack}
    <button type="button" class="icon-btn" onclick={onBack} aria-label={backLabel}>
      <Icon name="back" />
    </button>
  {:else if backHref}
    <a class="icon-btn" href={backHref} aria-label={backLabel}>
      <Icon name="back" />
    </a>
  {/if}
  <div class="topbar-text">
    <strong>{title}</strong>
    {#if subtitle}<small>{subtitle}</small>{/if}
  </div>
  {#if actions}
    <div class="topbar-actions">{@render actions()}</div>
  {/if}
</header>
