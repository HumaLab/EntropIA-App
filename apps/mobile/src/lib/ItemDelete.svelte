<!-- I4 S12/S14 named delete with real undo (07 `dlg-confirm` + `.snack`).

  The button names the item («Borrar «Acta 014»»); a single tap schedules
  the deferred delete (`pending-deletes.ts`): the item hides immediately
  via `isPending`, the snackbar offers «Deshacer» for 10 s, and the real
  `deleteItem` runs on expiry (undo restores it, nothing was deleted).
  The parent navigates back right after scheduling. When the travel
  warning applies (a confirmed package carries the item), the tap arms
  an explicit «Sí, borrar» confirm first (S6 preservation). -->
<script lang="ts">
  import { currentStrings, getLang } from "./i18n";
  import { friendlyBackendError } from "./errors";
  import Icon from "./ui/Icon.svelte";
  import { resolveDeleteWarning } from "./item-delete";
  import { forgetEmptyTranscript } from "./transcription";
  import { deleteItem, getItem, listExports } from "./store";
  import { schedulePendingDelete } from "./pending-deletes";

  interface Props {
    itemId: string;
    revision: number;
    batchId: string;
    label: string;
    /** Display title for the named button («Borrar «{title}»»); when
        absent the legacy `label` renders verbatim (InterviewScreen). */
    title?: string | null;
    /** Runs at the start of the deferred delete (expiry), before the
        real `deleteItem` — screens drop pending background jobs here. */
    beforeDelete?: () => void;
    /** Fires right after the delete is scheduled (item hidden, snackbar
        up): the parent navigates back to the batch here. */
    onDeleted: () => void;
  }

  let { itemId, revision, batchId, label, title = null, beforeDelete, onDeleted }: Props = $props();
  const s = currentStrings();

  const displayName = $derived(title ?? label);
  const buttonText = $derived(title ? `${s.delete} «${title}»` : label);

  let armed = $state(false);
  let warning: boolean | null = $state(null);
  let busy = $state(false);
  let error = $state<string | null>(null);

  async function schedule(): Promise<void> {
    busy = true;
    error = null;
    try {
      // T37: the pending label must never be empty (an untitled item
      // would drop its record on recovery and reappear after a kill).
      const scheduleLabel =
        displayName.trim().length > 0
          ? displayName
          : label.trim().length > 0
            ? label
            : itemId;
      await schedulePendingDelete("item", itemId, scheduleLabel, async () => {
        beforeDelete?.();
        await deleteItem(itemId);
        // T37: a really deleted interview drops its empty-transcript
        // marker too (harmless no-op for other item types).
        forgetEmptyTranscript(itemId);
      }, batchId);
      // The snackbar/pending mark already applied: navigate back so the
      // batch list (which hides pending items) is what the user sees.
      // A failed schedule keeps the screen open with the error instead.
      onDeleted();
    } catch (failure) {
      error = friendlyBackendError(failure, getLang());
    } finally {
      busy = false;
    }
  }

  async function arm(): Promise<void> {
    if (busy) return;
    busy = true;
    error = null;
    try {
      // Read the revision live: silent refreshes bump it while mounted.
      const needsWarning = await resolveDeleteWarning(itemId, revision, batchId, {
        getRevision: async (id) => (await getItem(id)).revision,
        listPackages: (id) => listExports(id),
      });
      if (!needsWarning) {
        busy = false;
        await schedule();
        return;
      }
      warning = true;
      armed = true;
    } catch (failure) {
      error = friendlyBackendError(failure, getLang());
    } finally {
      busy = false;
    }
  }

  function disarm(): void {
    armed = false;
    warning = null;
    error = null;
  }
</script>

<div class="danger-zone">
  {#if !armed}
    <button
      type="button"
      class="btn btn-ghost danger-ghost"
      onclick={() => void arm()}
      disabled={busy}
    >
      <Icon name="trash" size={20} />{buttonText}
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
        onclick={() => void schedule()}
        disabled={busy}
      >
        <Icon name="trash" size={20} />{s.confirmDelete}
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
  {/if}
  {#if error}
    <div class="banner banner-danger" role="alert">
      <Icon name="warning" size={18} /><span>{error}</span>
    </div>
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
