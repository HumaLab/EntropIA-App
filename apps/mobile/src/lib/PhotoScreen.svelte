<script lang="ts">
  import { convertFileSrc } from "@tauri-apps/api/core";
  import { capturePhoto, editPhoto, previewPhoto, type EditOptions } from "./capture";
  import FichaForm from "./FichaForm.svelte";
  import ItemDelete from "./ItemDelete.svelte";
  import Icon from "./ui/Icon.svelte";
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
  {#if error && !editing}
    <div class="banner banner-danger" role="alert">
      <Icon name="warning" size={18} /><span>{error}</span>
    </div>
  {/if}
  {#if gpsNotice}
    <div class="banner banner-warning" role="status">
      <Icon name="warning" size={18} /><span>{gpsNotice}</span>
    </div>
  {/if}
  {#if !original()}
    <button
      type="button"
      class="btn btn-secondary capture-btn"
      onclick={() => void takePhoto()}
      disabled={busy}
    >
      <Icon name="photo" size={20} />{s.takePhoto}
    </button>
  {:else}
    {@const shown = edited() ?? original()}
    {@const badge = edited() ? s.editedBadge : s.originalBadge}
    {#if thumbsLoading}
      <p class="loading" role="status">{s.thumbnailLoading}</p>
    {/if}
    <ul class="list">
      <li>
        <button
          type="button"
          class="row photo-main"
          onclick={() => (viewerOpen = true)}
          disabled={busy || !(shown && thumbs[shown.relPath])}
          aria-label={`${resolveItemTitle(item.itemType, null, lang)} · ${s.viewPhoto}`}
        >
          <span class="photo-thumb" aria-hidden="true">
            {#if shown && thumbs[shown.relPath]}
              <img
                src={thumbs[shown.relPath]}
                alt=""
              />
            {:else}
              <Icon name="photo" size={28} />
            {/if}
          </span>
          <span class="row-text">
            <strong>{resolveItemTitle(item.itemType, null, lang)}</strong>
            <small>{badge}</small>
            <span class="chip">
              {#if edited()}<Icon name="check" size={12} />{/if}{badge}
            </span>
          </span>
          <span class="chev" aria-hidden="true"><Icon name="back" /></span>
        </button>
        <div class="row-actions">
          <button
            type="button"
            class="icon-btn"
            onclick={() => {
              editing = !editing;
            }}
            disabled={busy}
            aria-label={s.editPage}
            aria-expanded={editing}
          >
            <Icon name="crop" />
          </button>
        </div>
        {#if editing}
          {@const editShown = edited() ?? original()}
          <PageEditor
            busy={busy}
            previewSrc={editShown && thumbs[editShown.relPath] ? thumbs[editShown.relPath] : null}
            hasPriorEdit={edited() != null}
            error={error}
            onApply={(options) => void applyEdit(options)}
            onClose={() => {
              editing = false;
            }}
          />
        {/if}
      </li>
    </ul>
  {/if}
  <FichaForm item={item} itemType="photo" onSaved={() => void refresh()} />
  {#if original()}
    <ItemDelete
      itemId={item.id}
      revision={item.revision}
      batchId={item.batchId}
      label={s.deletePhotoItem}
      onDeleted={goBatch}
    />
  {/if}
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
    gap: var(--sp-2);
  }

  .capture-btn {
    width: 100%;
  }

  .row.photo-main {
    min-height: 88px;
  }

  .photo-thumb {
    width: 64px;
    height: 64px;
    border-radius: var(--r8);
    flex: none;
    overflow: hidden;
    background: var(--elevated);
    border: 1px solid var(--hair);
    display: inline-flex;
    align-items: center;
    justify-content: center;
    color: var(--accent);
  }

  .photo-thumb img {
    width: 100%;
    height: 100%;
    object-fit: cover;
    display: block;
  }
</style>
