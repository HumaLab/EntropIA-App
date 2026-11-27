<script lang="ts">
  import { convertFileSrc } from "@tauri-apps/api/core";
  import { capturePhoto, previewPhoto } from "./capture";
  import type { EditFilter } from "./image-edit";
  import FichaForm from "./FichaForm.svelte";
  import ItemDelete from "./ItemDelete.svelte";
  import MoveItemSheet from "./MoveItemSheet.svelte";
  import Icon from "./ui/Icon.svelte";
  import { currentStrings, getLang, lang } from "./i18n";
  import { friendlyBackendError } from "./errors";
  import {
    autoCorrectRefreshAction,
    autoCorrectStatuses,
    cancelAutoCorrectFor,
    clearAutoCorrectFor,
    enqueueAutoCorrect,
    needsReplaceConfirm,
    onAutoCorrectDone,
  } from "./auto-correct";
  import {
    approxMeters,
    formatApproxNotice,
    gpsNoticeForShot,
    parseCaptureLocation,
    photoAccuracy,
  } from "./gps";
  import { loadGpsEnabled } from "./settings";
  import { formatItemDate, itemTypeLabel, metadataTitle, resolveItemTitle } from "./items";
  import { hashFor, itemRoute } from "./router";
  import { neighborId, neighbors } from "./swipe-nav";
  import { photoSiblingIds, resolveHeroPreviewUrl } from "./item-thumbs";
  import PageEditor from "./PageEditor.svelte";
  import PhotoViewer from "./PhotoViewer.svelte";
  import {
    getEditState,
    listItems,
    registerFile,
    removePhotoEdited,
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
  let thumbsToken = 0;
  /** Hero image URL that survives the auto-correct reload gap: when the
   * edited file arrives with a new relPath, its preview has not landed
   * yet, so the hero keeps the original (or previous) image instead of
   * going empty. Only `null` on the very first load. */
  let heroSrc = $state<string | null>(null);
  let busy = $state(false);
  let error = $state<string | null>(null);
  let moveOpen = $state(false);
  let gpsNotice = $state<string | null>(null);
  let editing = $state(false);
  let viewerOpen = $state(false);
  /** S9d: a «done» that arrived while the editor owned the photo;
   * the editor close already refreshes, so this only records intent. */
  let deferredPhoto = $state(false);
  /** Persisted edit params per photo (`undefined` = not fetched yet). */
  let photoParams = $state<Record<string, string | null | undefined>>({});
  /** R9e: photo «Más opciones» menu + armed «Reemplaza la edición actual». */
  let photoMenuOpen = $state(false);
  let armedRecorrect = $state(false);
  /** Batch-order photo ids for viewer/editor swipe (self fallback). */
  let siblingPhotoIds = $state<string[]>([]);
  /**
   * Viewer image URL that survives hash navigation: the next photo's
   * `previewPhoto` has not landed yet when its `getItem` swaps in, so
   * deriving `src` directly from `thumbs` unmounts `PhotoViewer`
   * (and its history entry) — the swipe then lands on the ficha with
   * the viewer closed. Keep the previous URL until the target preview
   * arrives (documents already do this: all page previews load up
   * front and the viewer swaps synchronously).
   */
  let viewerSrc = $state<string | null>(null);

  const photoNeighbors = $derived(neighbors(siblingPhotoIds, item.id));

  function goSibling(direction: -1 | 1): void {
    const target = neighborId(siblingPhotoIds, item.id, direction);
    if (target) window.location.hash = hashFor(itemRoute("photo", target));
  }

  function message(failure: unknown): string {
    return friendlyBackendError(failure, getLang());
  }

  /** Real ficha title (never «sin título» while one exists). */
  const title = $derived(resolveItemTitle(item.itemType, metadataTitle(item.metadata), lang));

  function original(): FileRow | undefined {
    return item.files.find((file) => file.role === "original");
  }

  function edited(): FileRow | undefined {
    return item.files.find((file) => file.role === "edited");
  }

  /** Screen-size (~2048 px) native preview for the item view. Merges per
   * file and never wipes the map: when the edited preview fails (rotated
   * image, missing file) the original preview stays on screen and the
   * failure is logged. Already cached relPaths are not re-requested, so
   * an auto-correct only fetches the new edited file. */
  async function loadThumbs(): Promise<void> {
    const token = ++thumbsToken;
    const wanted = [...item.files];
    thumbsLoading = true;
    try {
      const results = await Promise.all(
        wanted.map(async (file) => {
          const cached = thumbs[file.relPath];
          if (cached) return null;
          try {
            const preview = await previewPhoto(file.relPath);
            return [file.relPath, convertFileSrc(preview.path)] as const;
          } catch (failure) {
            console.warn(`[thumbs] preview failed for ${file.relPath}`, failure);
            return null;
          }
        }),
      );
      if (token !== thumbsToken) return;
      const fresh: Record<string, string> = {};
      for (const entry of results) {
        if (entry) fresh[entry[0]] = entry[1];
      }
      if (Object.keys(fresh).length > 0) thumbs = { ...thumbs, ...fresh };
    } finally {
      if (token === thumbsToken) thumbsLoading = false;
    }
  }

  $effect(() => {
    void item.revision;
    void loadThumbs();
  });

  // Sibling photo ids (batch order) for swipe navigation: reloaded
  // whenever the open photo changes; stale responses are dropped.
  $effect(() => {
    const batchId = item.batchId;
    const selfId = item.id;
    void (async () => {
      try {
        const rows = await listItems(batchId);
        if (item.batchId !== batchId || item.id !== selfId) return;
        siblingPhotoIds = photoSiblingIds(rows, selfId);
      } catch {
        if (item.batchId !== batchId || item.id !== selfId) return;
        siblingPhotoIds = [selfId];
      }
    })();
  });

  // Viewer source follows the freshest preview but never unmounts on
  // the navigation gap: while the next photo's preview loads, keep
  // showing the previous one so the swipe stays inside the viewer. The
  // hero helper also covers the auto-correct gap (edited file without a
  // preview yet falls back to the original of the same photo first).
  $effect(() => {
    if (!viewerOpen) {
      viewerSrc = null;
      return;
    }
    const next = resolveHeroPreviewUrl(item.files, thumbs, viewerSrc);
    if (next && next !== viewerSrc) viewerSrc = next;
  });

  // Hero source follows the freshest preview but never empties on the
  // auto-correct reload gap: while the edited preview loads, keep the
  // original (or previous) image on screen.
  $effect(() => {
    const next = resolveHeroPreviewUrl(item.files, thumbs, heroSrc);
    if (next && next !== heroSrc) heroSrc = next;
    if (!next && item.files.length === 0 && heroSrc !== null) heroSrc = null;
  });

  // Editor params follow the open photo: navigating with the editor
  // open (swipe) fetches the new target's stored edit so the keyed
  // PageEditor below remounts from the right initial params instead
  // of reusing the previous photo's (single-instance reuse kept the
  // stale quad/crop on the new image).
  $effect(() => {
    if (!editing) return;
    const targetId = item.id;
    if (photoParams[targetId] !== undefined) return;
    void (async () => {
      try {
        photoParams[targetId] = await getEditState(targetId);
      } catch {
        if (item.id !== targetId) return;
        photoParams[targetId] = null;
      }
    })();
  });

  // S9d live refresh: a background job for this photo reached «done».
  // Reload silently (parent keeps this component mounted, so scroll is
  // kept) and re-fetch previews for the new edited file (new relPath,
  // no stale cached thumbnail URL). While the editor is open, defer
  // until it closes. The viewer derives from item+thumbs, so it follows
  // the edited preview on its own once the reload lands.
  $effect(() => {
    const unsubscribe = onAutoCorrectDone((event) => {
      const action = autoCorrectRefreshAction(event, {
        kind: "photo",
        itemId: item.id,
        editing,
      });
      if (action === "ignore") return;
      if (action === "defer") {
        deferredPhoto = true;
        return;
      }
      void (async () => {
        await refresh();
        await loadThumbs();
      })();
    });
    return unsubscribe;
  });

  async function takePhoto(): Promise<void> {
    if (busy) return;
    busy = true;
    error = null;
    gpsNotice = null;
    try {
      const gpsEnabled = await loadGpsEnabled().catch(() => false);
      const photo = await capturePhoto(gpsEnabled, getLang());
      await registerFile(item.id, "original", photo.path);
      // S9d: background correction, never blocking the camera flow.
      void enqueueAutoCorrect(photo.path, { kind: "photo", itemId: item.id });
      if (gpsEnabled) {
        const accuracyM = photoAccuracy(photo, gpsEnabled);
        const status = parseCaptureLocation(photo);
        const notice = gpsNoticeForShot(gpsEnabled, status, accuracyM);
        if (notice === "none") {
          gpsNotice = s.gpsNoFixNotice;
        } else {
          const meters = approxMeters(status, accuracyM);
          if (meters !== null) gpsNotice = formatApproxNotice(s.gpsApproxNotice, meters);
        }
      }
      await refresh();
    } catch (failure) {
      error = message(failure) || s.captureError;
    } finally {
      busy = false;
    }
  }

  /** Open the editor: the persisted params restore its previous state. */
  async function openEditor(): Promise<void> {
    editing = !editing;
    // S9d: the editor now owns the params; the «corregida» chip goes.
    if (editing) clearAutoCorrectFor(item.id);
    if (editing && photoParams[item.id] === undefined) {
      try {
        photoParams[item.id] = await getEditState(item.id);
      } catch {
        photoParams[item.id] = null;
      }
    }
  }

  /** One autosaved edit: the edited file replaces the single edited
   reference (store rule); the original is never modified. Photos keep
   the pre-filter pipeline, so the filter is always `original`. No
   parent reload here: the overlay stays open across saves and the
   caller refreshes on close. */
  async function persistPhotoEdit(editedPath: string, _filter: EditFilter): Promise<void> {
    await registerFile(item.id, "edited", editedPath);
  }

  /** «Restablecer»: drop the photo edit and return to the original. */
  async function resetPhotoEdit(): Promise<boolean> {
    return removePhotoEdited(item.id);
  }

  /** R9e manual re-run of the auto-correct from the ORIGINAL (always
   * from the original file, never stacking edits). A manual edit asks
   * «Reemplaza la edición actual» first (two-tap arm); an auto edit or
   * no edit re-runs immediately. The Documents/Photos toggle is
   * bypassed: the user asked explicitly. */
  async function recorrectPhoto(): Promise<void> {
    if (busy) return;
    busy = true;
    error = null;
    try {
      const raw = await getEditState(item.id).catch(() => null);
      if (needsReplaceConfirm(raw, edited() !== undefined)) {
        armedRecorrect = !armedRecorrect;
        return;
      }
    } catch (failure) {
      error = message(failure);
      return;
    } finally {
      busy = false;
    }
    await runRecorrect();
  }

  async function confirmRecorrect(): Promise<void> {
    if (busy) return;
    await runRecorrect();
  }

  async function runRecorrect(): Promise<void> {
    const source = original();
    photoMenuOpen = false;
    armedRecorrect = false;
    if (source === undefined) return;
    // Manual: bypasses the Documents/Photos toggle; the chip shows progress.
    await enqueueAutoCorrect(
      source.relPath,
      { kind: "photo", itemId: item.id },
      { manual: true },
    );
    await refresh();
  }
</script>

<div class="photo">
  <p class="meta">
    {itemTypeLabel(item.itemType, lang)} · {formatItemDate(item.capturedAt)}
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
    {@const badge = edited() ? s.editedBadge : s.originalBadge}
    {#if thumbsLoading && !heroSrc}
      <p class="loading" role="status">{s.thumbnailLoading}</p>
    {/if}
    <ul class="list">
      <li>
        <button
          type="button"
          class="row photo-main photo-hero"
          onclick={() => (viewerOpen = true)}
          disabled={busy || !heroSrc}
          aria-label={`${title} · ${s.viewPhoto}`}
        >
          <span class="photo-hero-frame" aria-hidden="true">
            {#if heroSrc}
              <img
                src={heroSrc}
                alt=""
              />
            {:else}
              <Icon name="photo" size={28} />
            {/if}
          </span>
          <span class="photo-hero-meta">
            <span class="row-text">
              <strong>{title}</strong>
              <span class="chip">
                {#if edited()}<Icon name="check" size={12} />{/if}{badge}
              </span>
              {#if autoCorrectStatuses.get(item.id) === "working"}
                <span class="chip" role="status">{s.autoCorrecting}</span>
              {:else if autoCorrectStatuses.get(item.id) === "done"}
                <span class="chip ok" role="status">
                  <Icon name="check" size={12} />{s.autoCorrected}
                </span>
              {/if}
            </span>
            <span class="chev" aria-hidden="true"><Icon name="back" /></span>
          </span>
        </button>
        {#if editing}
          {@const originalFile = original()}
          {@const storedParams = photoParams[item.id]}
          {#if originalFile && storedParams !== undefined}
            {#key item.id}
            <PageEditor
              targetId={item.id}
              originalSrcPath={originalFile.relPath}
              originalPreviewSrc={thumbs[originalFile.relPath] ?? null}
              initialParamsJson={storedParams}
              hasEditedFile={edited() !== undefined}
              hasPrev={photoNeighbors.prevId !== null}
              hasNext={photoNeighbors.nextId !== null}
              prevLabel={s.prevPhoto}
              nextLabel={s.nextPhoto}
              onSwipeNavigate={(direction) => goSibling(direction)}
              onClose={() => {
                editing = false;
                // Drop the cached params so reopening refetches the
                // stored edit, then show the new badge/revision.
                photoParams[item.id] = undefined;
                // S9d: a correction deferred while the editor owned the
                // photo lands now (the refresh below picks it up).
                deferredPhoto = false;
                void (async () => {
                  await refresh();
                  await loadThumbs();
                })();
              }}
              persistEdited={(editedPath, filter) => persistPhotoEdit(editedPath, filter)}
              removeEdited={() => resetPhotoEdit()}
            />
            {/key}
          {:else}
            <p class="loading" role="status">{s.loading}</p>
          {/if}
        {/if}
      </li>
    </ul>
  {/if}
  {#if original()}
    <button
      type="button"
      class="btn btn-ghost capture-btn"
      onclick={() => {
        photoMenuOpen = !photoMenuOpen;
        armedRecorrect = false;
      }}
      aria-expanded={photoMenuOpen}
      disabled={busy}
    >
      <Icon name="dots" size={20} />{s.moreOptions}
    </button>
    {#if photoMenuOpen}
      <div class="photo-menu">
        <div class="row-actions">
          <button
            type="button"
            class="btn btn-ghost"
            onclick={() => void recorrectPhoto()}
            disabled={busy}
            aria-expanded={armedRecorrect}
          >
            <Icon name="perspective" size={18} />{s.recorrect}
          </button>
        </div>
        {#if armedRecorrect}
          <div class="row-actions">
            <button
              type="button"
              class="btn btn-secondary"
              onclick={() => void confirmRecorrect()}
              disabled={busy}
            >
              {s.replaceEditConfirm}
            </button>
            <button
              type="button"
              class="btn btn-ghost"
              onclick={() => (armedRecorrect = false)}
              disabled={busy}
            >
              {s.cancel}
            </button>
          </div>
        {/if}
      </div>
    {/if}
  {/if}
  <FichaForm item={item} itemType="photo" onSaved={() => void refresh()} />
  {#if original()}
    <button
      type="button"
      class="btn btn-ghost capture-btn"
      onclick={() => (moveOpen = !moveOpen)}
      aria-expanded={moveOpen}
      disabled={busy}
    >
      <Icon name="dots" size={20} />{s.moveItem}
    </button>
    {#if moveOpen}
      <MoveItemSheet
        itemId={item.id}
        currentBatchId={item.batchId}
        onMoved={() => {
          moveOpen = false;
          void refresh();
        }}
        onClosed={() => (moveOpen = false)}
      />
    {/if}
  {/if}
  {#if original()}
    <ItemDelete
      itemId={item.id}
      revision={item.revision}
      batchId={item.batchId}
      label={s.deletePhotoItem}
      onDeleted={() => {
        // S9d: deleting the item drops its pending correction job.
        cancelAutoCorrectFor(item.id);
        goBatch();
      }}
    />
  {/if}
  {#if viewerOpen && viewerSrc}
    <PhotoViewer
      src={viewerSrc}
      alt={`${title} (${edited() ? s.editedBadge : s.originalBadge})`}
      closeLabel={s.closeViewer}
      onClose={() => (viewerOpen = false)}
      editLabel={s.editPage}
      onEdit={() => {
        viewerOpen = false;
        void openEditor();
      }}
      onPrev={photoNeighbors.prevId !== null ? () => goSibling(-1) : null}
      onNext={photoNeighbors.nextId !== null ? () => goSibling(1) : null}
      hasPrev={photoNeighbors.prevId !== null}
      hasNext={photoNeighbors.nextId !== null}
      prevLabel={s.prevPhoto}
      nextLabel={s.nextPhoto}
    />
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

  /* Hero preview: the thumbnail grows to ~80% of the screen width,
     centered, aspect preserved and capped so the ficha and the actions
     stay usable; landscape narrows the frame instead. */
  .row.photo-main.photo-hero {
    flex-direction: column;
    align-items: stretch;
    min-height: 0;
  }

  .photo-hero-frame {
    width: 80%;
    max-width: 26rem;
    margin-inline: auto;
    border-radius: var(--r8);
    overflow: hidden;
    background: var(--elevated);
    border: 1px solid var(--hair);
    display: flex;
    align-items: center;
    justify-content: center;
    color: var(--accent);
    min-height: 96px;
  }

  .photo-hero-frame img {
    width: 100%;
    height: auto;
    max-height: 40dvh;
    object-fit: contain;
    display: block;
  }

  .photo-hero-meta {
    display: flex;
    align-items: center;
    gap: var(--sp-3);
    width: 100%;
  }

  @media (orientation: landscape) {
    .photo-hero-frame {
      width: 46%;
    }

    .photo-hero-frame img {
      max-height: 56dvh;
    }
  }

  /* R9e per-photo «Más opciones» menu (mirrors the document page menu). */
  .photo-menu {
    display: grid;
    gap: var(--sp-1);
    padding-bottom: var(--sp-2);
  }

  .photo-menu .row-actions {
    padding-bottom: 0;
  }
</style>
