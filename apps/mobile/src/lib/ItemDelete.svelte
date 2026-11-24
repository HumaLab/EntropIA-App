<script lang="ts">
  import { currentStrings, getLang } from "./i18n";
  import { friendlyBackendError } from "./errors";
  import { needsTravelWarning } from "./export";
  import { deleteItem, listExports } from "./store";

  interface Props {
    itemId: string;
    revision: number;
    batchId: string;
    label: string;
    onDeleted: () => void;
  }

  let { itemId, revision, batchId, label, onDeleted }: Props = $props();
  const s = currentStrings();

  let armed = $state(false);
  let warning: boolean | null = $state(null);
  let busy = $state(false);
  let error = $state<string | null>(null);

  async function arm(): Promise<void> {
    armed = true;
    error = null;
    warning = null;
    try {
      const packages = await listExports(batchId);
      warning = needsTravelWarning(itemId, revision, packages);
    } catch {
      // When the packages cannot be listed, warn: deleting may lose data.
      warning = true;
    }
  }

  function disarm(): void {
    armed = false;
    warning = null;
    error = null;
  }

  async function confirm(): Promise<void> {
    if (busy) return;
    busy = true;
    error = null;
    try {
      await deleteItem(itemId);
      onDeleted();
    } catch (failure) {
      error = friendlyBackendError(failure, getLang());
    } finally {
      busy = false;
    }
  }
</script>

<div class="item-delete">
  {#if !armed}
    <button onclick={() => void arm()}>{label}</button>
  {:else}
    {#if warning}
      <p class="warning" role="note">{s.travelWarning}</p>
    {/if}
    <div class="buttons">
      <button onclick={() => void confirm()} disabled={busy}>{s.deleteItemArmed}</button>
      <button type="button" onclick={disarm} disabled={busy}>{s.cancel}</button>
    </div>
    {#if error}
      <p class="error" role="alert">{error}</p>
    {/if}
  {/if}
</div>

<style>
  .item-delete {
    display: flex;
    flex-direction: column;
    gap: 0.5rem;
    margin-top: 0.5rem;
  }

  .buttons {
    display: flex;
    flex-wrap: wrap;
    gap: 0.5rem;
  }

  button {
    padding: 0.5rem 1rem;
    font-size: 1rem;
    align-self: start;
  }

  .warning {
    margin: 0;
    color: #7a4a00;
    font-weight: bold;
  }

  .error {
    color: #b00020;
  }
</style>
