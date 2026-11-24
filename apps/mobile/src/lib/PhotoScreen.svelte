<script lang="ts">
  import { convertFileSrc } from "@tauri-apps/api/core";
  import { capturePhoto, editPhoto, previewPhoto, type EditOptions } from "./capture";
  import FichaForm from "./FichaForm.svelte";
  import ItemDelete from "./ItemDelete.svelte";
  import { currentStrings, getLang, lang } from "./i18n";
  import { friendlyBackendError } from "./errors";
  import { parseCaptureLocation } from "./gps";
  import { loadGpsEnabled } from "./settings";
  import { formatItemDate, resolveItemTitle } from "./items";
  import PageEditor from "./PageEditor.svelte";
  import PhotoViewer from "./PhotoViewer.svelte";
  import {
    registerFile,
    type FileRow,
    type ItemDetail,
  } from "./store";

  interface Props {
    item: ItemDetail;
    refresh: () => Promise<void>;
    goBatch: () => void;
  }

  let { item, refresh, goBatch }: Props = $props();
  const s = currentStrings();

  let thumbs = $state<Record<string, string>>({});
  let thumbsLoading = $state(false);
  let busy = $state(false);
  let error = $state<string | null>(null);
  let gpsNotice = $state<string | null>(null);
  let editing = $state(false);
  let viewerOpen = $state(false);

  function message(failure: unknown): string {
    return friendlyBackendError(failure, getLang());
  }

  function original(): FileRow | undefined {
    return item.files.find((file) => file.role === "original");
  }

  function edited(): FileRow | undefined {
    return item.files.find((file) => file.role === "edited");
  }

  /** Screen-size (~2048 px) native preview for the item view. */
  async function loadThumbs(): Promise<void> {
    thumbsLoading = true;
    try {
      const entries = await Promise.all(
        item.files.map(async (file) => {
          const preview = await previewPhoto(file.relPath);
          return [file.relPath, convertFileSrc(preview.path)] as const;
        }),
      );
      thumbs = Object.fromEntries(entries);
    } catch {
      thumbs = {};
    } finally {
      thumbsLoading = false;
    }
  }

  $effect(() => {
    void item.revision;
    void loadThumbs();
  });

  async function takePhoto(): Promise<void> {
    if (busy) return;
    busy = true;
    error = null;
    gpsNotice = null;
    try {
      const gpsEnabled = await loadGpsEnabled().catch(() => false);
      const photo = await capturePhoto(gpsEnabled);
      await registerFile(item.id, "original", photo.path);
      if (gpsEnabled && parseCaptureLocation(photo) === "none") {
        gpsNotice = s.gpsNoFixNotice;
      }
      await refresh();
    } catch (failure) {
      error = message(failure) || s.captureError;
    } finally {
      busy = false;
    }
  }

  async function applyEdit(options: EditOptions): Promise<void> {
    const src = edited() ?? original();
    if (!src) return;
    busy = true;
    error = null;
    gpsNotice = null;
    try {
      const gpsEnabled = await loadGpsEnabled().catch(() => false);
      const result = await editPhoto(src.relPath, options, gpsEnabled);
      // Re-editing replaces the single edited reference (store rule).
      await registerFile(item.id, "edited", result.path);
      editing = false;
      await refresh();
    } catch (failure) {
      error = message(failure);
    } finally {
      busy = false;
    }
  }
</script>

<div class="photo">
  <p class="meta">
    {resolveItemTitle(item.itemType, null, lang)} · {s.revisionLabel} {item.revision} ·
    {formatItemDate(item.capturedAt)}
  </p>
  {#if error}
    <p class="error" role="alert">{error}</p>
  {/if}
  {#if gpsNotice}
    <p class="hint" role="status">{gpsNotice}</p>
  {/if}
  {#if !original()}
    <div class="buttons">
      <button onclick={() => void takePhoto()} disabled={busy}>{s.takePhoto}</button>
    </div>
  {:else}
    {@const shown = edited() ?? original()}
    {#if thumbsLoading}
      <p>{s.thumbnailLoading}</p>
    {/if}
    {#if shown && thumbs[shown.relPath]}
      <button type="button" class="zoom" onclick={() => (viewerOpen = true)} aria-label={s.viewPhoto}>
        <img
          src={thumbs[shown.relPath]}
          alt={`${resolveItemTitle(item.itemType, null, lang)} (${edited() ? s.editedBadge : s.originalBadge})`}
        />
      </button>
    {/if}
    <p class="badges">
      {#if edited()}
        <span>{s.editedBadge}</span>
      {:else}
        <span>{s.originalBadge}</span>
      {/if}
    </p>
    <div class="buttons">
      <button
        onclick={() => {
          editing = !editing;
        }}
        disabled={busy}>{s.editPage}</button
      >
      <ItemDelete
        itemId={item.id}
        revision={item.revision}
        batchId={item.batchId}
        label={s.deletePhotoItem}
        onDeleted={goBatch}
      />
    </div>
    {#if editing}
      {@const editShown = edited() ?? original()}
      <PageEditor
        busy={busy}
        previewSrc={editShown && thumbs[editShown.relPath] ? thumbs[editShown.relPath] : null}
        hasPriorEdit={edited() != null}
        onApply={(options) => void applyEdit(options)}
        onClose={() => {
          editing = false;
        }}
      />
    {/if}
  {/if}
  <FichaForm item={item} itemType="photo" onSaved={() => void refresh()} />
  {#if viewerOpen}
    {@const vshown = edited() ?? original()}
    {#if vshown && thumbs[vshown.relPath]}
      <PhotoViewer
        src={thumbs[vshown.relPath]}
        alt={`${resolveItemTitle(item.itemType, null, lang)} (${edited() ? s.editedBadge : s.originalBadge})`}
        closeLabel={s.closeViewer}
        onClose={() => (viewerOpen = false)}
      />
    {/if}
  {/if}
</div>

<style>
  .photo {
    display: flex;
    flex-direction: column;
    gap: 0.5rem;
  }

  .meta {
    margin: 0;
    color: #555;
  }

  .buttons {
    display: flex;
    flex-wrap: wrap;
    gap: 0.5rem;
  }

  button {
    padding: 0.5rem 1rem;
    font-size: 1rem;
  }

  .error {
    color: #ff7a7a;
  }

  .hint {
    font-size: 0.85rem;
    color: #555;
  }

  img {
    max-width: 100%;
    height: auto;
    display: block;
    margin: 0.25rem 0;
  }

  .zoom {
    padding: 0;
    border: none;
    background: none;
    display: block;
    max-width: 100%;
  }

  .zoom img {
    margin: 0.25rem 0;
  }

  .badges {
    margin: 0;
    font-size: 0.85rem;
    color: #555;
  }
</style>
