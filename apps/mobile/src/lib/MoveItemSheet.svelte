<!-- R10 S10 «Mover a otro lote»: a simple sheet listing every batch
  except the one the item already sits in. The parent stays on the item
  screen and refreshes once the move lands. -->
<script lang="ts">
  import { onMount } from "svelte";
  import Icon from "./ui/Icon.svelte";
  import { currentStrings, getLang } from "./i18n";
  import { friendlyBackendError } from "./errors";
  import { otherBatches } from "./batches";
  import {
    listBatches,
    moveItem,
    type BatchSummary,
  } from "./store";

  interface Props {
    itemId: string;
    currentBatchId: string;
    onMoved: (targetBatchId: string) => void;
    onClosed: () => void;
  }

  let { itemId, currentBatchId, onMoved, onClosed }: Props = $props();
  const s = currentStrings();

  let batches = $state<BatchSummary[]>([]);
  let loading = $state(true);
  let busy = $state(false);
  let error = $state<string | null>(null);

  const targets = $derived(otherBatches(batches, currentBatchId));

  onMount(() => {
    void (async () => {
      try {
        batches = await listBatches();
      } catch (failure) {
        error = friendlyBackendError(failure, getLang());
      } finally {
        loading = false;
      }
    })();
  });

  async function move(targetId: string): Promise<void> {
    if (busy) return;
    busy = true;
    error = null;
    try {
      await moveItem(itemId, targetId);
      onMoved(targetId);
    } catch (failure) {
      error = friendlyBackendError(failure, getLang());
    } finally {
      busy = false;
    }
  }
</script>

<section class="card" aria-label={s.moveToBatch}>
  <h3 class="eyebrow">{s.moveToBatch}</h3>
  {#if loading}
    <p class="loading" role="status">{s.loading}</p>
  {:else if error && targets.length === 0}
    <div class="banner banner-danger" role="alert">
      <Icon name="warning" size={18} /><span>{error}</span>
    </div>
  {:else if targets.length === 0}
    <p class="empty">{s.moveNoOtherBatch}</p>
  {:else}
    <ul class="list">
      {#each targets as target (target.id)}
        <li>
          <button
            type="button"
            class="row"
            onclick={() => void move(target.id)}
            disabled={busy}
          >
            <span class="row-text">
              <strong>{target.name}</strong>
            </span>
            <span class="chev" aria-hidden="true"><Icon name="back" /></span>
          </button>
        </li>
      {/each}
    </ul>
    {#if error}
      <div class="banner banner-danger" role="alert">
        <Icon name="warning" size={18} /><span>{error}</span>
      </div>
    {/if}
  {/if}
  <button type="button" class="btn btn-ghost" onclick={onClosed} disabled={busy}>
    {s.cancel}
  </button>
</section>
