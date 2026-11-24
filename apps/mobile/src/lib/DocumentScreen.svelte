<script lang="ts">
  import { convertFileSrc } from "@tauri-apps/api/core";
  import { captureDocumentSession, capturePhoto, editPhoto, previewPhoto } from "./capture";
  import { editedFilter } from "./image-edit";
  import { canMoveDown, canMoveUp, movePage, pageLabel, validateReorder } from "./document-pages";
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
    addEdited,
    addPage,
    deletePage,
    reorderPages,
    type ItemDetail,
    type PageDetail,
  } from "./store";
  import type { EditOptions } from "./capture";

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
  let editingPageId = $state<string | null>(null);
  let viewer = $state<{ src: string; alt: string } | null>(null);

  function message(failure: unknown): string {
    return friendlyBackendError(failure, getLang());
  }

  function pageIds(): string[] {
    return item.pages.map((page) => page.pageId);
  }

  function latestFile(page: PageDetail): string | null {
    const edited = page.files.find((file) => file.role === "edited");
    const original = page.files.find((file) => file.role === "original");
    return (edited ?? original)?.relPath ?? null;
  }

  /** Screen-size (~2048 px) native previews for the page view. */
  async function loadThumbs(): Promise<void> {
    thumbsLoading = true;
    try {
      const entries = await Promise.all(
        item.pages.flatMap((page) =>
          page.files.map(async (file) => {
            const preview = await previewPhoto(file.relPath);
            return [file.relPath, convertFileSrc(preview.path)] as const;
          }),
        ),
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

  async function capturePages(): Promise<void> {
    if (busy) return;
    busy = true;
    error = null;
    gpsNotice = null;
    try {
      const gpsEnabled = await loadGpsEnabled().catch(() => false);
      const session = await captureDocumentSession(gpsEnabled);
      for (const path of session.paths) {
        await addPage(item.id, path);
      }
      if (gpsEnabled) {
        const missing = session.paths.some(
          (_, index) => parseCaptureLocation(session, index) === "none",
        );
        if (missing) gpsNotice = s.gpsNoFixNotice;
      }
      await refresh();
    } catch (failure) {
      error = message(failure) || s.captureError;
    } finally {
      busy = false;
    }
  }

  /** «Volver a sacar» creates a NEW page; the original is never replaced. */
  async function retakePage(): Promise<void> {
    if (busy) return;
    busy = true;
    error = null;
    gpsNotice = null;
    try {
      const gpsEnabled = await loadGpsEnabled().catch(() => false);
      const photo = await capturePhoto(gpsEnabled);
      await addPage(item.id, photo.path);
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

  async function move(pageId: string, direction: -1 | 1): Promise<void> {
    if (busy) return;
    const ordered = movePage(pageIds(), pageId, direction);
    if (validateReorder(pageIds(), ordered) !== null) return;
    busy = true;
    error = null;
    try {
      await reorderPages(item.id, ordered);
      await refresh();
    } catch (failure) {
      error = message(failure);
    } finally {
      busy = false;
    }
  }

  async function removePage(pageId: string): Promise<void> {
    if (busy || item.pages.length <= 1) return;
    busy = true;
    error = null;
    try {
      await deletePage(pageId);
      if (editingPageId === pageId) editingPageId = null;
      await refresh();
    } catch (failure) {
      error = message(failure);
    } finally {
      busy = false;
    }
  }

  async function applyEdit(pageId: string, options: EditOptions): Promise<void> {
    const page = item.pages.find((entry) => entry.pageId === pageId);
    const src = page ? latestFile(page) : null;
    if (!page || !src) return;
    busy = true;
    error = null;
    gpsNotice = null;
    try {
      const gpsEnabled = await loadGpsEnabled().catch(() => false);
      const edited = await editPhoto(src, options, gpsEnabled);
      // Re-editing replaces the page's edited reference (store rule),
      // keeping the filter that produced it so re-editing shows it.
      await addEdited(pageId, edited.path, options.filter ?? "original");
      editingPageId = null;
      await refresh();
    } catch (failure) {
      error = message(failure);
    } finally {
      busy = false;
    }
  }

</script>

<div class="doc">
  <p class="meta">
    {resolveItemTitle(item.itemType, null, lang)} · {s.revisionLabel} {item.revision} ·
    {formatItemDate(item.capturedAt)}
  </p>
  <div class="buttons">
    <button onclick={() => void capturePages()} disabled={busy}>{s.capturePages}</button>
  </div>
  {#if error}
    <p class="error" role="alert">{error}</p>
  {/if}
  {#if gpsNotice}
    <p class="hint" role="status">{gpsNotice}</p>
  {/if}
  {#if thumbsLoading}
    <p>{s.thumbnailLoading}</p>
  {/if}
  <ol>
    {#each item.pages as page, index (page.pageId)}
      {@const edited = page.files.find((file) => file.role === "edited")}
      {@const original = page.files.find((file) => file.role === "original")}
      {@const shown = edited ?? original}
      <li>
        <p>{pageLabel(index, item.pages.length, lang)}</p>
        {#if shown && thumbs[shown.relPath]}
          <button
            type="button"
            class="zoom"
            onclick={() =>
              viewer = {
                src: thumbs[shown.relPath],
                alt: `${pageLabel(index, item.pages.length, lang)} (${edited ? s.editedBadge : s.originalBadge})`,
              }}
            aria-label={s.viewPhoto}
          >
            <img
              src={thumbs[shown.relPath]}
              alt={`${pageLabel(index, item.pages.length, lang)} (${edited ? s.editedBadge : s.originalBadge})`}
            />
          </button>
        {/if}
        <p class="badges">
          {#if edited}
            <span>{s.editedBadge}</span>
          {:else}
            <span>{s.originalBadge}</span>
          {/if}
        </p>
        <div class="buttons">
          <button
            onclick={() => void move(page.pageId, -1)}
            disabled={busy || !canMoveUp(pageIds(), page.pageId)}>{s.moveUp}</button
          >
          <button
            onclick={() => void move(page.pageId, 1)}
            disabled={busy || !canMoveDown(pageIds(), page.pageId)}>{s.moveDown}</button
          >
          <button
            onclick={() => void removePage(page.pageId)}
            disabled={busy || item.pages.length <= 1}
            title={item.pages.length <= 1 ? s.deleteLastPageDisabled : undefined}
            >{s.deletePage}</button
          >
          <button onclick={() => void retakePage()} disabled={busy}>{s.retakePage}</button>
          <button
            onclick={() => {
              editingPageId = editingPageId === page.pageId ? null : page.pageId;
            }}
            disabled={busy}>{s.editPage}</button
          >
        </div>
        {#if editingPageId === page.pageId}
          {@const editSrc = latestFile(page)}
          <PageEditor
            busy={busy}
            showFilter
            initialFilter={editedFilter(page.files)}
            previewSrc={shown && thumbs[shown.relPath] ? thumbs[shown.relPath] : null}
            srcPath={editSrc}
            hasPriorEdit={edited != null}
            onApply={(options) => void applyEdit(page.pageId, options)}
            onClose={() => {
              editingPageId = null;
            }}
          />
        {/if}
      </li>
    {/each}
  </ol>
  <FichaForm item={item} itemType="document" onSaved={() => void refresh()} />
  <ItemDelete
    itemId={item.id}
    revision={item.revision}
    batchId={item.batchId}
    label={s.deleteDocument}
    onDeleted={goBatch}
  />
  {#if viewer}
    <PhotoViewer src={viewer.src} alt={viewer.alt} closeLabel={s.closeViewer} onClose={() => (viewer = null)} />
  {/if}
</div>

<style>
  .doc {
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

  ol {
    margin: 0.5rem 0;
    padding-left: 1.25rem;
    display: flex;
    flex-direction: column;
    gap: 1rem;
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
