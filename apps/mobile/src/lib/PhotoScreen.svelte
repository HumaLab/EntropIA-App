<!-- I4 S12 (07 `s-foto`): Foto with «Contenido · Texto · Ficha» tabs.

  Contenido: hero card (Original/Editada, Texto chip) with Ver en
  grande (viewer), Editar (touch editor), Corregir automáticamente
  (replace confirm when edited) and Reconocer texto (→ Texto tab).
  Texto: the OCR panel (copy, re-run, missing-model notice). Ficha:
  grouped FichaForm + move + named photo delete (deferred, Deshacer,
  back to batch). No «Volver a sacar»: photos hold a single original
  (backend rule `page already has its original`), so a retake cannot
  append — reported as an I4 deviation. -->
<script lang="ts">
  import { untrack } from "svelte";
  import { convertFileSrc } from "@tauri-apps/api/core";
  import { capturePhoto, previewPhoto } from "./capture";
  import type { EditFilter } from "./image-edit";
  import FichaForm from "./FichaForm.svelte";
  import ItemDelete from "./ItemDelete.svelte";
  import MoveItemSheet from "./MoveItemSheet.svelte";
  import Icon from "./ui/Icon.svelte";
  import Tabs from "./ui/Tabs.svelte";
  import BottomSheet from "./ui/BottomSheet.svelte";
  import Chip from "./ui/Chip.svelte";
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
  import { maybeEnqueueAutoOcr } from "./ocr-auto";
  import { formatItemDate, itemTypeLabel, metadataTitle, resolveItemTitle } from "./items";
  import { batchHash, hashFor, itemRoute } from "./router";
  import { neighborId, neighbors } from "./swipe-nav";
  import { photoSiblingIds } from "./item-thumbs";
  import { isRecordPending } from "./item-delete";
  import { subscribePending, type PendingRecord } from "./pending-deletes";
  import {
    missingPreviewRelPaths,
    neighborPreloadIds,
    nextThumbsLoad,
    pendingNeighborPreloads,
    resolveHeroSrc,
    resolveViewerSrc,
    shouldEndThumbsLoading,
    siblingNavBase,
    editorPreviewToFetch,
    type ThumbsLoad,
  } from "./photo-viewer-nav";
  import PageEditor from "./PageEditor.svelte";
  import OcrPanel from "./OcrPanel.svelte";
  import PhotoViewer from "./PhotoViewer.svelte";
  import {
    EDITOR_MARKER,
    VIEWER_MARKER,
    replaceSiblingUrl,
    type OverlayHistoryAdapter,
  } from "./overlay-history";
  import {
    getEditState,
    getItem,
    listItems,
    listOcrTargets,
    registerFile,
    removePhotoEdited,
    type FileRow,
    type ItemDetail,
    type OcrTarget,
  } from "./store";
  import { buildOcrTextLookup, resolveOcrSourcePath } from "./ocr";
  import { sharedOcrQueue } from "./ocr-queue";

  interface Props {
    item: ItemDetail;
    refresh: () => Promise<void>;
    goBatch: () => void;
  }

  let { item, refresh, goBatch }: Props = $props();
  const s = currentStrings();

  /** I4 S12 (07 `s-foto` tabs): same mounting rules as Documento —
      Contenido and Ficha stay mounted, Texto mounts per visit. */
  let tab = $state("contenido");
  let textoNonce = $state(0);
  /** Texto tab one-tap run (set by «Reconocer texto»). */
  let ocrAutoRun = $state(false);

  const tabs = [
    { id: "contenido", label: s.tabContent },
    { id: "texto", label: s.tabText },
    { id: "ficha", label: s.fichaTitle },
  ];

  function selectTab(id: string): void {
    tab = id;
    if (id === "texto") {
      textoNonce += 1;
    } else {
      ocrAutoRun = false;
    }
  }

  /** «Reconocer texto»: jump to the Texto tab and one-tap run the
      panel (saved text just shows). */
  function gotoOcr(): void {
    ocrAutoRun = true;
    textoNonce += 1;
    tab = "texto";
  }

  let thumbs = $state<Record<string, string>>({});
  let thumbsLoading = $state(false);
  /** Latest started thumbnail load: only it may settle the spinner.
   * A stale item load (or an earlier same-item overlap) never clears
   * — or sticks — `thumbsLoading`. */
  let thumbsLatest: ThumbsLoad | null = null;
  /** Known neighbor file lists so a thumbs merge never refetches them
   * via `getItem` (plain map: never reactive, never tracked). */
  let neighborFilesKnown: Record<string, readonly string[]> = {};
  /** Hero image URL, owned by the item it was resolved for: the SAME
   * item's original survives the auto-correct reload gap (edited file
   * with a new relPath whose preview has not landed yet), but
   * navigation to another item never reuses the previous image.
   * Only `null` on the very first load. */
  let heroSrc = $state<string | null>(null);
  let heroItemId = $state<string | null>(null);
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
  /** R9e armed «Reemplaza la edición actual» for the photo. */
  let armedRecorrect = $state(false);
  // R13 S7 «Texto» chip: one bulk read per item view refresh (the
  // same single query as the batch list), reloaded when this item's
  // batch changes, on queue events (batch/auto runs) and after a
  // manual save closes the panel.
  let ocrTargets = $state<OcrTarget[]>([]);
  const ocrLookup = $derived(buildOcrTextLookup(ocrTargets));
  async function refreshOcrLookup(batchId: string): Promise<void> {
    try {
      const targets = await listOcrTargets(batchId);
      if (item.batchId !== batchId) return;
      ocrTargets = targets;
    } catch {
      // A failed reload keeps the previous chip.
    }
  }
  $effect(() => {
    const batchId = item.batchId;
    void refreshOcrLookup(batchId);
    const unsubscribe = sharedOcrQueue.subscribe(() => {
      void refreshOcrLookup(batchId);
    });
    return unsubscribe;
  });
  /** Batch-order photo ids for viewer/editor swipe (self fallback). */
  let siblingRows: { id: string; itemType: string }[] = $state([]);
  // T37: items hiding behind a pending delete stay out of the swipe
  // order (they are filtered from every list until expiry/undo).
  let pendingList = $state<PendingRecord[]>([]);
  const siblingPhotoIds = $derived(
    photoSiblingIds(
      siblingRows.filter((row) => !isRecordPending(pendingList, "item", row.id)),
      item.id,
    ),
  );
  /**
   * Viewer image URL, owned by the item it was resolved for. Sibling
   * navigation swaps `item` while the viewer stays open: the target
   * photo's `previewPhoto` has not landed yet, so the viewer shows a
   * loading state for the target item instead of unmounting (which
   * would drop its history entry) and instead of keeping the previous
   * photo on screen (which froze the carousel on photo A). The only
   * allowed reuse is the SAME item's image across the auto-correct
   * reload gap.
   */
  let viewerSrc = $state<string | null>(null);
  let viewerItemId = $state<string | null>(null);

  const photoNeighbors = $derived(neighbors(siblingPhotoIds, item.id));

  /** Target of the last arrow tap until the route swaps it in, so rapid
   * taps keep advancing instead of repeating the same neighbour. */
  let pendingSiblingId: string | null = null;

  function goSibling(direction: -1 | 1): void {
    const base = siblingNavBase(pendingSiblingId, item.id, siblingPhotoIds);
    const target = neighborId(siblingPhotoIds, base, direction);
    if (!target) return;
    pendingSiblingId = target;
    const hash = hashFor(itemRoute("photo", target));
    // In-overlay swipe (viewer or editor open): replace the URL in
    // place so the overlay keeps exactly one history entry across
    // swipes. `replaceState` fires no `hashchange`, so notify the
    // router manually; without an overlay a plain hash sets the route.
    if (editing || viewerOpen) {
      const marker = editing ? EDITOR_MARKER : VIEWER_MARKER;
      const adapter = window.history as unknown as OverlayHistoryAdapter;
      if (replaceSiblingUrl(adapter, marker, hash)) {
        window.dispatchEvent(new Event("hashchange"));
        return;
      }
    }
    window.location.hash = hash;
  }

  function message(failure: unknown): string {
    return friendlyBackendError(failure, getLang());
  }

  /** Real ficha title (never «sin título» while one exists). */
  const title = $derived(resolveItemTitle(item.itemType, metadataTitle(item.metadata), lang));
  /** Current image for the Texto panel (edited wins, else original). */
  const ocrSrc = $derived(resolveOcrSourcePath(item.files));

  function original(): FileRow | undefined {
    return item.files.find((file) => file.role === "original");
  }

  function edited(): FileRow | undefined {
    return item.files.find((file) => file.role === "edited");
  }

  /** Fetch cached-missing previews and merge them by relPath. Merges
   * always apply: the map is keyed by stored relPath (never wiped), so
   * a late response for another item cannot corrupt the current one —
   * it only fills that item's own keys. No global token drops the new
   * item's fetch on navigation. Already cached relPaths are not
   * re-requested, so an auto-correct only fetches the new edited file.
   * Screen-size (~2048 px) native previews, same as before. */
  /** relPaths whose preview failed: only then may the unprocessed
   * original stand in for the last processing layer. */
  let previewFailed = $state<ReadonlySet<string>>(new Set());

  async function fetchPreviewsFor(
    relPaths: readonly string[],
    files?: readonly { role: string; relPath: string }[],
  ): Promise<void> {
    const failedNow: string[] = [];
    // Read outside tracking: callers run inside a `$effect` whose
    // synchronous reads would otherwise resubscribe on every merge.
    const known = untrack(() => thumbs);
    const missing = relPaths.filter((relPath) => !known[relPath]);
    if (missing.length === 0) return;
    const results = await Promise.all(
      missing.map(async (relPath) => {
        try {
          const preview = await previewPhoto(relPath);
          return [relPath, convertFileSrc(preview.path)] as const;
        } catch (failure) {
          console.warn(`[thumbs] preview failed for ${relPath}`, failure);
          failedNow.push(relPath);
          return null;
        }
      }),
    );
    const fresh: Record<string, string> = {};
    for (const entry of results) {
      if (entry) fresh[entry[0]] = entry[1];
    }
    if (Object.keys(fresh).length > 0) thumbs = { ...thumbs, ...fresh };
    if (failedNow.length > 0) {
      previewFailed = new Set([...untrack(() => previewFailed), ...failedNow]);
      // The final layer failed: fetch the original as its stand-in.
      const fallback = untrack(() =>
        files ? missingPreviewRelPaths(files, thumbs, previewFailed) : [],
      );
      if (fallback.length > 0) await fetchPreviewsFor(fallback);
    }
  }

  /** Screen-size (~2048 px) native previews for the open photo. The
   * per-load token scopes the spinner: rapid navigation to a fully
   * cached item settles via its own empty load, and two overlapping
   * same-item loads settle only when the latest lands. */
  async function loadThumbs(): Promise<void> {
    const completing = nextThumbsLoad(thumbsLatest, item.id);
    thumbsLatest = completing;
    const snapshot = untrack(() => thumbs);
    const files = [...item.files];
    const wanted = missingPreviewRelPaths(files, snapshot, untrack(() => previewFailed));
    if (wanted.length === 0) {
      if (shouldEndThumbsLoading(thumbsLatest, completing, item.id)) {
        thumbsLoading = false;
      }
      return;
    }
    thumbsLoading = true;
    try {
      await fetchPreviewsFor(wanted, files);
    } finally {
      if (shouldEndThumbsLoading(thumbsLatest, completing, item.id)) {
        thumbsLoading = false;
      }
    }
  }

  /** Preload the immediate neighbors' previews (at most prev+next) so
   * sibling navigation is instant. Best-effort and light: only items
   * adjacent in batch order, same ~2048 px previews, merged into the
   * shared map, failures logged and ignored. Missing relPaths are
   * decided BEFORE `getItem` from the known file lists, so a thumbs
   * merge never refetches an already-cached neighbor. */
  async function preloadNeighbors(): Promise<void> {
    const ids = neighborPreloadIds(siblingPhotoIds, item.id);
    const snapshot = untrack(() => thumbs);
    const pending = pendingNeighborPreloads(ids, neighborFilesKnown, snapshot);
    for (const id of pending) {
      try {
        const detail = await getItem(id);
        const finalLayer = missingPreviewRelPaths([...detail.files], {}, new Set());
        neighborFilesKnown[id] = finalLayer;
        await fetchPreviewsFor(
          missingPreviewRelPaths([...detail.files], untrack(() => thumbs), untrack(() => previewFailed)),
          [...detail.files],
        );
      } catch (failure) {
        console.warn(`[thumbs] neighbor preload failed for ${id}`, failure);
      }
    }
  }

  $effect(() => {
    void item.id;
    void item.revision;
    void loadThumbs();
    void preloadNeighbors();
  });

  // Sibling photo rows (batch order) for swipe navigation: reloaded
  // whenever the open photo changes; stale responses are dropped.
  // Pending deletes filter reactively in `siblingPhotoIds` above.
  $effect(() => {
    const batchId = item.batchId;
    const selfId = item.id;
    void (async () => {
      try {
        const rows = await listItems(batchId);
        if (item.batchId !== batchId || item.id !== selfId) return;
        siblingRows = rows;
      } catch {
        if (item.batchId !== batchId || item.id !== selfId) return;
        siblingRows = [{ id: selfId, itemType: "photo" }];
      }
    })();
  });

  $effect(() =>
    subscribePending((records) => {
      pendingList = records;
    }),
  );

  // Viewer source follows the freshest preview of the OPEN item but
  // never shows another item's image: while the target photo's preview
  // loads, the viewer shows its loading state (staying mounted, history
  // entry kept). The previous image survives only the SAME item's
  // auto-correct reload gap (edited file without a preview yet falls
  // back to that item's original).
  $effect(() => {
    if (!viewerOpen) {
      viewerSrc = null;
      viewerItemId = null;
      return;
    }
    const next = resolveViewerSrc(
      item.id,
      item.files,
      thumbs,
      viewerItemId ? { itemId: viewerItemId, src: viewerSrc } : null,
      previewFailed,
    );
    viewerSrc = next.src;
    viewerItemId = item.id;
  });

  // Hero source follows the freshest preview of the OPEN item but never
  // shows another item's image: navigation to a photo without a cached
  // preview empties the hero (placeholder/loading) instead of keeping
  // the previous photo on screen. The SAME item's image survives the
  // auto-correct reload gap.
  $effect(() => {
    const next = resolveHeroSrc(
      item.id,
      item.files,
      thumbs,
      heroItemId ? { itemId: heroItemId, src: heroSrc } : null,
      previewFailed,
    );
    heroSrc = next;
    heroItemId = item.id;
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
      const saved = await registerFile(item.id, "original", photo.path);
      // S9d: background correction, never blocking the camera flow.
      void enqueueAutoCorrect(photo.path, { kind: "photo", itemId: item.id });
      // T51 S6/S7: automatic fast OCR after each saved photo (fire
      // and forget: setting + fast model gate inside, never blocks).
      void maybeEnqueueAutoOcr(item.id, saved.relPath ?? photo.path, "photo");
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
  // The editor edits the original: fetch its preview on open (viewers
  // only fetch the final layer, so it is usually not cached yet).
  $effect(() => {
    if (!editing) return;
    const missing = editorPreviewToFetch(item.files, untrack(() => thumbs));
    if (missing) void fetchPreviewsFor([missing]);
  });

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
    const saved = await registerFile(item.id, "edited", editedPath);
    // T51 S6: a manual edit saves a new edited image. The enqueue is
    // unconditional (fire and forget); the queue skips text from the
    // full model, so the auto run effectively re-runs only when the
    // prior text is absent or fast.
    void maybeEnqueueAutoOcr(item.id, saved.relPath ?? editedPath, "photo");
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
  <Tabs {tabs} active={tab} label={s.photoSections} onSelect={selectTab} />
  <div role="tabpanel" id="contenido-panel" aria-labelledby="tab-contenido" hidden={tab !== "contenido"}>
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
        class="btn btn-primary block capture-btn"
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
      <div class="pagecard">
        <div class="phead">
          <span class="thumb" aria-hidden="true">
            {#if heroSrc}
              <img src={heroSrc} alt="" />
            {:else}
              <Icon name="photo" size={24} />
            {/if}
          </span>
          <span class="pmeta">
            <b>{title}</b>
            <span class="chiprow">
              <Chip
                variant={edited() ? "ok" : "neutral"}
                icon={edited() ? "check" : "photo"}
                text={badge}
              />
              {#if ocrLookup.hasText(item.id)}
                <span role="status" aria-label={s.ocrTextBadgeLabel}>
                  <Chip variant="ok" icon="check" text={s.ocrTextBadge} />
                </span>
              {/if}
              {#if autoCorrectStatuses.get(item.id) === "working"}
                <Chip variant="neutral" text={s.autoCorrecting} />
              {:else if autoCorrectStatuses.get(item.id) === "done"}
                <Chip variant="ok" icon="check" text={s.autoCorrected} />
              {/if}
            </span>
          </span>
        </div>
        <div class="pacts">
          <button
            type="button"
            class="btn btn-secondary"
            onclick={() => (viewerOpen = true)}
            disabled={busy || !heroSrc}
            aria-label={`${title} · ${s.viewPhoto}`}
          >
            {s.viewPhoto}
          </button>
          <button
            type="button"
            class="btn btn-ghost"
            onclick={() => void openEditor()}
            disabled={busy}
          >
            {s.editPage}
          </button>
        </div>
        <div class="pacts">
          <button
            type="button"
            class="btn btn-ghost"
            onclick={() => void recorrectPhoto()}
            disabled={busy}
            aria-expanded={armedRecorrect}
          >
            <Icon name="perspective" size={18} />{s.recorrect}
          </button>
          <button
            type="button"
            class="btn btn-ghost"
            onclick={gotoOcr}
            disabled={busy}
          >
            <Icon name="document" size={18} />{s.recognizeText}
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
      <button
        type="button"
        class="btn btn-ghost block capture-btn"
        onclick={() => (moveOpen = !moveOpen)}
        aria-expanded={moveOpen}
        disabled={busy}
      >
        <Icon name="dots" size={20} />{s.moveItem}
      </button>
    {/if}
  </div>
  {#if tab === "texto"}
    {#key textoNonce}
      <div role="tabpanel" id="texto-panel" aria-labelledby="tab-texto">
      {#if ocrSrc}
        <OcrPanel
          targetId={item.id}
          srcPath={ocrSrc}
          autoRun={ocrAutoRun}
          closable={false}
          onClose={() => {}}
        />
      {/if}
      </div>
    {/key}
  {/if}
  <div role="tabpanel" id="ficha-panel" aria-labelledby="tab-ficha" hidden={tab !== "ficha"}>
    <FichaForm item={item} itemType="photo" onSaved={() => void refresh()} />
    {#if original()}
      <h2 class="eyebrow eyebrow-danger">{s.dangerZone}</h2>
      <ItemDelete
        itemId={item.id}
        revision={item.revision}
        batchId={item.batchId}
        label={s.deletePhotoItem}
        title={title}
        beforeDelete={() => {
          // S9d: deleting the item drops its pending correction job.
          cancelAutoCorrectFor(item.id);
        }}
        onDeleted={goBatch}
      />
    {/if}
  </div>
  {#if original()}
    <!-- I4 S12 (07 `ov-mover`): the move sheet lives in a BottomSheet. -->
    <BottomSheet
      open={moveOpen}
      label={s.moveToBatch}
      onClose={() => (moveOpen = false)}
    >
      <MoveItemSheet
        itemId={item.id}
        currentBatchId={item.batchId}
        onMoved={(targetBatchId) => {
          moveOpen = false;
          // Point back at the NEW batch immediately instead of
          // waiting for the silent item refresh (the old back link
          // kept the previous batch until the reload landed).
          window.location.hash = batchHash(targetBatchId);
        }}
        onClosed={() => (moveOpen = false)}
      />
    </BottomSheet>
  {/if}
  {#if viewerOpen}
    <PhotoViewer
      src={viewerSrc}
      alt={`${title} (${edited() ? s.editedBadge : s.originalBadge})`}
      closeLabel={s.closeViewer}
      loadingLabel={s.loading}
      zoomInLabel={s.zoomIn}
      zoomOutLabel={s.zoomOut}
      zoomResetLabel={s.zoomReset}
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
</style>
