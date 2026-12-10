<!-- I2 S14 global snackbar host (07 artboard `.snack`): auto-mounted once
  in `App.svelte`. The store owns timing; this host only renders:
  message + optional «Deshacer» (≥48 dp), `role="status"` /
  `aria-live="polite"`, fixed above the bottom bars with the
  safe-area inset, no motion (reduced-motion safe by construction). -->
<script lang="ts">
  import { getLang, stringsFor, subscribeLang, type Lang } from "../i18n";
  import { subscribeSnack, undoSnack, type SnackSnapshot } from "../snackbar";

  let lang = $state<Lang>(getLang());
  let snack = $state<SnackSnapshot | null>(null);

  $effect(() => {
    const stopLang = subscribeLang(() => {
      lang = getLang();
    });
    const stopSnack = subscribeSnack((next) => {
      snack = next;
    });
    return () => {
      stopLang();
      stopSnack();
    };
  });

  const s = $derived(stringsFor(lang));
</script>

{#if snack}
  <div class="snack-host" role="status" aria-live="polite">
    <span class="snack-msg">{snack.message}</span>
    {#if snack.hasUndo}
      <button
        type="button"
        class="snack-undo"
        onclick={() => void undoSnack()}
      >
        {s.undo}
      </button>
    {/if}
  </div>
{/if}
