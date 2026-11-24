<script lang="ts">
  import { currentStrings, getLang } from "./i18n";
  import { friendlyBackendError } from "./errors";
  import Icon from "./ui/Icon.svelte";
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

<div class="danger-zone">
  {#if !armed}
    <button type="button" class="btn btn-ghost danger-ghost" onclick={() => void arm()}>
      <Icon name="trash" size={20} />{label}
    </button>
  {:else}
    {#if warning}
      <div class="banner banner-warning" role="note">
        <Icon name="warning" size={18} /><span>{s.travelWarning}</span>
      </div>
    {/if}
    <div class="danger-actions">
      <button
        type="button"
        class="btn btn-danger"
        onclick={() => void confirm()}
        disabled={busy}
      >
        <Icon name="trash" size={20} />{s.deleteItemArmed}
      </button>
      <button
        type="button"
        class="icon-btn"
        onclick={disarm}
        disabled={busy}
        aria-label={s.cancel}
      >
        <Icon name="close" />
      </button>
    </div>
    {#if error}
      <div class="banner banner-danger" role="alert">
        <Icon name="warning" size={18} /><span>{error}</span>
      </div>
    {/if}
  {/if}
</div>

<style>
  .danger-actions {
    display: flex;
    align-items: center;
    gap: var(--sp-2);
  }

  .danger-actions .btn {
    flex: 1;
    min-width: 0;
  }

  .danger-ghost {
    width: 100%;
    color: var(--danger);
    border-color: rgba(226, 111, 127, 0.5);
  }

  .danger-ghost:hover:not(:disabled) {
    background: rgba(226, 111, 127, 0.12);
    border-color: var(--danger);
  }
</style>
