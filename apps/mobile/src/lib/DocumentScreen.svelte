<script lang="ts">
  import { convertFileSrc } from "@tauri-apps/api/core";
  import { untrack } from "svelte";
  import { editorPreviewToFetch, missingPreviewRelPaths } from "./photo-viewer-nav";
  import { captureDocumentSession, capturePhoto, previewPhoto } from "./capture";
  import type { EditFilter } from "./image-edit";
  import { canMoveDown, canMoveUp, movePage, pageLabel, validateReorder } from "./document-pages";
  import { neighborId, neighbors } from "./swipe-nav";
  import {
    closedPageMenuAfterRetake,
    dropPageParams,
    resolveDocViewerSrc,
  } from "./doc-viewer-nav";
  import { batchHash } from "./router";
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
    sessionAccuraciesList,
  } from "./gps";
  import { loadGpsEnabled } from "./settings";
  import { maybeEnqueueAutoOcr } from "./ocr-auto";
  import { buildOcrTextLookup, resolveOcrSourcePath } from "./ocr";
  import { sharedOcrQueue } from "./ocr-queue";
  import { formatItemDate, itemTypeLabel } from "./items";
  import PageEditor from "./PageEditor.svelte";
  import OcrPanel from "./OcrPanel.svelte";
  import PhotoViewer from "./PhotoViewer.svelte";
  import { resolveHeroPreviewUrl } from "./item-thumbs";
  import {
    addEdited,
    addPage,
    deletePage,
    getEditState,
    listOcrTargets,
    removePageEdited,
    reorderPages,
    type ItemDetail,
    type OcrTarget,
    type PageDetail,
  } from "./store";

  interface Props {
    item: ItemDetail;
    refresh: () => Promise<void>;
    goBatch: () => void;
  }

  let { item, refresh, goBatch }: Props = $props();
  const s = currentStrings();

  let thumbs = $state<Record<string, string>>({});
  /** relPaths whose preview failed: only then may a page show its
   * unprocessed original instead of the last processing layer. */
  let previewFailed = $state<ReadonlySet<string>>(new Set());

  /** Fetch previews for `relPaths`, merging successes and recording
   * failures. Returns whether any failed (so a fallback pass can fetch
   * the originals). `keep` drops the results of a superseded load. */
  async function fetchRelPaths(
    relPaths: readonly string[],
    keep: () => boolean = () => true,
  ): Promise<boolean> {
    if (relPaths.length === 0) return false;
    const results = await Promise.all(
      relPaths.map(async (relPath) => {
        try {
          const preview = await previewPhoto(relPath);
          return { relPath, url: convertFileSrc(preview.path) };
        } catch (failure) {
          console.warn(`[thumbs] preview failed for ${relPath}`, failure);
          return { relPath, url: null };
        }
      }),
    );
    if (!keep()) return false;
    const fresh: Record<string, string> = {};
    const failedNow: string[] = [];
    for (const entry of results) {
      if (entry.url) fresh[entry.relPath] = entry.url;
      else failedNow.push(entry.relPath);
    }
    if (Object.keys(fresh).length > 0) thumbs = { ...thumbs, ...fresh };
    if (failedNow.length > 0) previewFailed = new Set([...previewFailed, ...failedNow]);
    return failedNow.length > 0;
  }

  /** Missing final-layer previews (or original fallbacks after a failure)
   * for the given pages, read outside reactive tracking. */
  function missingFor(pages: readonly { files: readonly { role: string; relPath: string }[] }[]): string[] {
    return untrack(() => [
      ...new Set(pages.flatMap((page) => missingPreviewRelPaths(page.files, thumbs, previewFailed))),
    ]);
  }
  let thumbsLoading = $state(false);
  let thumbsToken = 0;
  let busy = $state(false);
  let pageView = $state<"list" | "grid">("list");
  let error = $state<string | null>(null);
  let moveOpen = $state(false);
  let gpsNotice = $state<string | null>(null);
  let editingPageId = $state<string | null>(null);
  /** S9d: «done» events that arrived while the editor owned the page.
   * The editor close already refreshes, so this only records intent. */
  let deferredPages = $state<string[]>([]);
  /** Persisted edit params per page (`undefined` = not fetched yet). */
  let pageParams = $state<Record<string, string | null | undefined>>({});
  let armedDeletePageId = $state<string | null>(null);
  /** R9b: one open per-page «Más» menu at a time (mirrors the batch
   * row overflow): the row itself stays clean, every action is labeled. */
  let openMenuPageId = $state<string | null>(null);
  /** T42 S7: one open «Reconocer texto» panel at a time. */
  let ocrOpenPageId = $state<string | null>(null);
  /** One-tap run: true only while the panel was opened by the user's
   * menu tap (D2: opening it any other way never auto-starts). */
  let ocrAutoRun = $state(false);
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
      // A failed reload keeps the previous chips.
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
  let viewer = $state<{ src: string | null; alt: string; pageId: string } | null>(
    null,
  );

  function message(failure: unknown): string {
    return friendlyBackendError(failure, getLang());
  }

  function pageIds(): string[] {
    return item.pages.map((page) => page.pageId);
  }

  /** Viewer/editor neighbor pages in page order (viewer may be null). */
  const viewerNeighbors = $derived(neighbors(pageIds(), viewer?.pageId ?? ""));
  const editingNeighbors = $derived(neighbors(pageIds(), editingPageId ?? ""));

  /** Viewer label for a page (badges come from the file roles, so the
   * alt text is available even while its preview still loads). */
  function viewerAlt(pageId: string): string {
    const index = item.pages.findIndex((page) => page.pageId === pageId);
    const page = index >= 0 ? item.pages[index] : undefined;
    const edited = page?.files.some((file) => file.role === "edited") ?? false;
    return `${pageLabel(Math.max(0, index), item.pages.length, lang)} (${edited ? s.editedBadge : s.originalBadge})`;
  }

  /** Fetch the cached-missing previews for one page and merge them.
   * Best-effort: failures stay on the loading state and are logged. */
  async function fetchPagePreviews(pageId: string): Promise<void> {
    const page = item.pages.find((candidate) => candidate.pageId === pageId);
    if (!page) return;
    // Final layer first; the original only as the fallback of a failure.
    if (await fetchRelPaths(missingFor([page]))) await fetchRelPaths(missingFor([page]));
  }

  /** Viewer swipe: hop to the previous/next page, staying open. The
   * target resolves like the photo viewer: navigate even when its
   * preview is not cached (loading state), fetch it on demand, and
   * swap it in when it lands — never silently stay put. */
  function goViewerSibling(direction: -1 | 1): void {
    if (!viewer) return;
    const target = neighborId(pageIds(), viewer.pageId, direction);
    if (!target) return;
    const page = item.pages.find((candidate) => candidate.pageId === target);
    if (!page) return;
    const next = resolveDocViewerSrc(
      target,
      page.files,
      thumbs,
      viewer.src !== undefined
        ? { pageId: viewer.pageId, src: viewer.src }
        : null,
      previewFailed,
    );
    viewer = { src: next.src, alt: viewerAlt(target), pageId: target };
    if (next.loading) void fetchPagePreviews(target);
  }

  /**
   * Editor swipe: retarget to the previous/next page. The editor
   * flushed its autosave before calling; refresh picks up the saved
   * state for the new page like the close path does.
   */
  function goEditingSibling(direction: -1 | 1): void {
    if (!editingPageId) return;
    const target = neighborId(pageIds(), editingPageId, direction);
    if (!target) return;
    clearAutoCorrectFor(target);
    editingPageId = target;
    if (pageParams[target] === undefined) {
      void (async () => {
        try {
          pageParams[target] = await getEditState(target);
        } catch {
          pageParams[target] = null;
        }
      })();
    }
    void (async () => {
      await refresh();
      await loadThumbs();
    })();
  }

  /** The ORIGINAL file: every editor save runs from this file, never
   from a previous edit, so quality never degrades. */
  function originalFile(page: PageDetail): string | null {
    return page.files.find((file) => file.role === "original")?.relPath ?? null;
  }

  /** Screen-size (~2048 px) native previews for the page view. Merges
   * per file and never wipes the map: when an edited preview fails the
   * original preview stays on screen and the failure is logged. Already
   * cached relPaths are not re-requested, so an auto-correct only
   * fetches the new edited file. */
  async function loadThumbs(): Promise<void> {
    const token = ++thumbsToken;
    const keep = () => token === thumbsToken;
    thumbsLoading = true;
    try {
      // Only each page's last processing layer is shown, so only it is
      // fetched; a second pass fetches originals for failed finals.
      if (await fetchRelPaths(missingFor(item.pages), keep)) {
        if (keep()) await fetchRelPaths(missingFor(item.pages), keep);
      }
    } finally {
      if (token === thumbsToken) thumbsLoading = false;
    }
  }

  $effect(() => {
    void item.revision;
    void loadThumbs();
  });

  // S9d live refresh: a background job for a shown page reached «done».
  // Reload the item silently (the parent keeps this component mounted,
  // so scroll is kept) and re-fetch previews for the new edited file
  // (new relPath, no stale cached thumbnail URL). While the editor owns
  // the page, defer until it closes.
  $effect(() => {
    const unsubscribe = onAutoCorrectDone((event) => {
      const action = autoCorrectRefreshAction(event, {
        kind: "document",
        pageIds: pageIds(),
        editingPageId,
      });
      if (action === "ignore") return;
      if (action === "defer") {
        if (!deferredPages.includes(event.targetId)) {
          deferredPages = [...deferredPages, event.targetId];
        }
        return;
      }
      void (async () => {
        await refresh();
        await loadThumbs();
      })();
    });
    return unsubscribe;
  });

  // An open viewer follows the freshest preview: after the silent reload
  // the edited file has a new relPath, so point the viewer at it instead
  // of the stale original (the viewer stays open, no scroll loss). The
  // previous image stays until the edited preview arrives.
  $effect(() => {
    const currentViewer = viewer;
    if (!currentViewer) return;
    const page = item.pages.find((candidate) => candidate.pageId === currentViewer.pageId);
    const url = resolveHeroPreviewUrl(page?.files ?? [], thumbs, currentViewer.src, previewFailed);
    if (url && url !== currentViewer.src) {
      viewer = { ...currentViewer, src: url };
    }
  });

  async function capturePages(): Promise<void> {
    if (busy) return;
    busy = true;
    error = null;
    gpsNotice = null;
    try {
      const gpsEnabled = await loadGpsEnabled().catch(() => false);
      const session = await captureDocumentSession(gpsEnabled, getLang());
      for (const path of session.paths) {
        const page = await addPage(item.id, path);
        // S9d: background correction, never blocking the camera flow.
        void enqueueAutoCorrect(path, { kind: "document", pageId: page.pageId });
        // T51 S6/S7: automatic fast OCR after each saved page (fire
        // and forget: setting + fast model gate inside, never blocks).
        void maybeEnqueueAutoOcr(
          page.pageId,
          resolveOcrSourcePath(page.files) ?? path,
          "page",
        );
      }
      if (gpsEnabled) {
        // «sin señal» wins over the milder approximate notice: any
        // shot with no fix shows the no-fix banner, else the worst
        // approximate meters across the coarse shots.
        const accuracies = sessionAccuraciesList(session, gpsEnabled);
        const notices = session.paths.map((_, index) =>
          gpsNoticeForShot(
            gpsEnabled,
            parseCaptureLocation(session, index),
            accuracies[index] ?? null,
          ),
        );
        if (notices.includes("none")) {
          gpsNotice = s.gpsNoFixNotice;
        } else {
          let worst: number | null = null;
          for (let index = 0; index < session.paths.length; index++) {
            const meters = approxMeters(
              parseCaptureLocation(session, index),
              accuracies[index] ?? null,
            );
            if (meters !== null && (worst === null || meters > worst)) worst = meters;
          }
          if (worst !== null) gpsNotice = formatApproxNotice(s.gpsApproxNotice, worst);
        }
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
    // The retake runs from the open per-page menu: close it so the
    // new page (appended at the end) does not inherit a stale menu.
    openMenuPageId = closedPageMenuAfterRetake(openMenuPageId);
    try {
      const gpsEnabled = await loadGpsEnabled().catch(() => false);
      const photo = await capturePhoto(gpsEnabled, getLang());
      const page = await addPage(item.id, photo.path);
      // S9d: background correction, never blocking the camera flow.
      void enqueueAutoCorrect(photo.path, { kind: "document", pageId: page.pageId });
      // T51 S6/S7: automatic fast OCR after the retaken page (fire
      // and forget: setting + fast model gate inside, never blocks).
      void maybeEnqueueAutoOcr(
        page.pageId,
        resolveOcrSourcePath(page.files) ?? photo.path,
        "page",
      );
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
      // S9d: a deleted page drops its pending correction job.
      cancelAutoCorrectFor(pageId);
      await deletePage(pageId);
      if (editingPageId === pageId) editingPageId = null;
      armedDeletePageId = null;
      armedRecorrectPageId = null;
      if (ocrOpenPageId === pageId) {
        ocrOpenPageId = null;
        ocrAutoRun = false;
      }
      if (openMenuPageId === pageId) openMenuPageId = null;
      // Drop its cached edit params so a reopened editor for another
      // page never reads the gone page's stored state.
      pageParams = dropPageParams(pageParams, pageId);
      await refresh();
    } catch (failure) {
      error = message(failure);
    } finally {
      busy = false;
    }
  }

  /** R9e: armed «Reemplaza la edición actual» per page (two-tap confirm
   * for re-running the auto-correct over a manual edit). */
  let armedRecorrectPageId = $state<string | null>(null);

  /** R9b: one open per-page menu at a time; leaving the row drops its
   * delete arm so a hidden confirm never survives. */
  function togglePageMenu(pageId: string): void {
    if (openMenuPageId === pageId) {
      openMenuPageId = null;
      armedDeletePageId = null;
      armedRecorrectPageId = null;
    } else {
      openMenuPageId = pageId;
      armedDeletePageId = null;
      armedRecorrectPageId = null;
    }
  }

  /** R9e manual re-run of the auto-correct from the ORIGINAL (always
   * from the original file, never stacking edits). A manual edit asks
   * «Reemplaza la edición actual» first (two-tap arm); an auto edit or
   * no edit re-runs immediately. The Documents/Photos toggle is
   * bypassed: the user asked explicitly. The chip shows progress and
   * the list refreshes when the job settles. */
  async function recorrectPage(page: PageDetail): Promise<void> {
    if (busy) return;
    busy = true;
    error = null;
    try {
      const raw = await getEditState(page.pageId).catch(() => null);
      const hasEdited = page.files.some((file) => file.role === "edited");
      if (needsReplaceConfirm(raw, hasEdited)) {
        armedRecorrectPageId =
          armedRecorrectPageId === page.pageId ? null : page.pageId;
        return;
      }
    } catch (failure) {
      error = message(failure);
      return;
    } finally {
      busy = false;
    }
    // The job itself runs unlocked: the «Corrigiendo…» chip shows
    // progress and the epoch guard drops overlapping runs.
    await runRecorrect(page);
  }

  async function confirmRecorrect(page: PageDetail): Promise<void> {
    if (busy) return;
    await runRecorrect(page);
  }

  async function runRecorrect(page: PageDetail): Promise<void> {
    const original = originalFile(page);
    openMenuPageId = null;
    armedRecorrectPageId = null;
    if (original === null) return;
    await enqueueAutoCorrect(
      original,
      { kind: "document", pageId: page.pageId },
      { manual: true },
    );
    await refresh();
  }

  /** Open the editor: the persisted params restore its previous state. */
  // The page editor edits the original: fetch its preview on open
  // (pages only fetch the final layer, so it is usually not cached).
  $effect(() => {
    const pageId = editingPageId;
    if (!pageId) return;
    const page = item.pages.find((candidate) => candidate.pageId === pageId);
    if (!page) return;
    const missing = editorPreviewToFetch(page.files, untrack(() => thumbs));
    if (missing) void fetchRelPaths([missing]);
  });

  async function openEditor(pageId: string): Promise<void> {    if (editingPageId === pageId) {
      editingPageId = null;
      return;
    }
    // S9d: the editor now owns the params; the «corregida» chip goes.
    clearAutoCorrectFor(pageId);
    editingPageId = pageId;
    armedDeletePageId = null;
    armedRecorrectPageId = null;
    if (pageParams[pageId] === undefined) {
      try {
        pageParams[pageId] = await getEditState(pageId);
      } catch {
        pageParams[pageId] = null;
      }
    }
  }

  /** One autosaved edit: the edited file replaces the page's single
   edited reference (store rule); the original is never modified. No
   parent reload here: the overlay stays open across saves and the
   caller refreshes on close. */
  async function persistPageEdit(
    pageId: string,
    editedPath: string,
    filter: EditFilter,
  ): Promise<void> {
    const saved = await addEdited(pageId, editedPath, filter);
    // T51 S6: a manual edit saves a new edited image. The enqueue is
    // unconditional (fire and forget); the queue skips text from the
    // full model, so the auto run effectively re-runs only when the
    // prior text is absent or fast.
    void maybeEnqueueAutoOcr(pageId, saved.relPath ?? editedPath, "page");
  }

  /** «Restablecer»: drop the page edit and return to the original. */
  async function resetPageEdit(pageId: string): Promise<boolean> {
    return removePageEdited(pageId);
  }

</script>

<div class="doc">
  <p class="meta">
    {itemTypeLabel(item.itemType, lang)} · {formatItemDate(item.capturedAt)}
  </p>
  <button
    type="button"
    class="btn btn-secondary capture-btn"
    onclick={() => void capturePages()}
    disabled={busy}
  >
    <Icon name="document" size={20} />{s.capturePages}
  </button>
  {#if error && editingPageId === null}
    <div class="banner banner-danger" role="alert">
      <Icon name="warning" size={18} /><span>{error}</span>
    </div>
  {/if}
  {#if gpsNotice}
    <div class="banner banner-warning" role="status">
      <Icon name="warning" size={18} /><span>{gpsNotice}</span>
    </div>
  {/if}
  {#if thumbsLoading}
    <p class="loading" role="status">{s.thumbnailLoading}</p>
  {/if}
  {#if item.pages.length > 1}
    <div class="seg-tabs" role="group" aria-label={lang === "es" ? "Vista de páginas" : "Page view"}>
      <button
        type="button"
        class="seg-tab"
        class:active={pageView === "list"}
        onclick={() => (pageView = "list")}
      >
        {lang === "es" ? "Lista" : "List"}
      </button>
      <button
        type="button"
        class="seg-tab"
        class:active={pageView === "grid"}
        onclick={() => (pageView = "grid")}
      >
        {lang === "es" ? "Cuadrícula" : "Grid"}
      </button>
    </div>
  {/if}
  <ol class="list" class:pages-grid={pageView === "grid"}>
    {#each item.pages as page, index (page.pageId)}
      {@const edited = page.files.find((file) => file.role === "edited")}
      {@const heroUrl = resolveHeroPreviewUrl(page.files, thumbs, null, previewFailed)}
      {@const label = pageLabel(index, item.pages.length, lang)}
      {@const badge = edited ? s.editedBadge : s.originalBadge}
      <li>
        <button
          type="button"
          class="row page-main page-hero"
          onclick={() =>
            heroUrl
              ? (viewer = {
                  src: heroUrl,
                  alt: `${label} (${badge})`,
                  pageId: page.pageId,
                })
              : null}
          disabled={busy || !heroUrl}
          aria-label={`${label} · ${s.viewPhoto}`}
        >
          <span class="page-hero-frame" aria-hidden="true">
            {#if heroUrl}
              <img
                src={heroUrl}
                alt=""
              />
            {:else}
              <Icon name="document" size={28} />
            {/if}
          </span>
          <span class="page-hero-meta">
            <span class="row-text">
              <strong>{label}</strong>
              <span class="chip-group">
                <span class="chip">
                  {#if edited}<Icon name="check" size={12} />{/if}{badge}
                </span>
                {#if ocrLookup.hasText(page.pageId)}
                  <span class="chip" role="status" aria-label={s.ocrTextBadgeLabel}>
                    {s.ocrTextBadge}
                  </span>
                {/if}
                {#if autoCorrectStatuses.get(page.pageId) === "working"}
                  <span class="chip" role="status">{s.autoCorrecting}</span>
                {:else if autoCorrectStatuses.get(page.pageId) === "done"}
                  <span class="chip ok" role="status">
                    <Icon name="check" size={12} />{s.autoCorrected}
                  </span>
                {/if}
              </span>
            </span>
            <span class="chev" aria-hidden="true"><Icon name="back" /></span>
          </span>
        </button>
        <div class="row-actions">
          <button
            type="button"
            class="btn btn-ghost page-more"
            onclick={() => togglePageMenu(page.pageId)}
            disabled={busy}
            aria-label={s.moreOptions}
            aria-expanded={openMenuPageId === page.pageId}
            aria-controls={`page-menu-${page.pageId}`}
          >
            <Icon name="dots" size={20} />{s.moreOptions}
          </button>
        </div>
        {#if openMenuPageId === page.pageId}
          <div class="page-menu" id={`page-menu-${page.pageId}`}>
            <div class="row-actions">
              <button
                type="button"
                class="btn btn-ghost move-up"
                onclick={() => void move(page.pageId, -1)}
                disabled={busy || !canMoveUp(pageIds(), page.pageId)}
              >
                <Icon name="back" size={18} />{s.moveUp}
              </button>
              <button
                type="button"
                class="btn btn-ghost move-down"
                onclick={() => void move(page.pageId, 1)}
                disabled={busy || !canMoveDown(pageIds(), page.pageId)}
              >
                <Icon name="back" size={18} />{s.moveDown}
              </button>
              <button
                type="button"
                class="btn btn-ghost"
                onclick={() => void retakePage()}
                disabled={busy}
              >
                <Icon name="photo" size={18} />{s.retakePage}
              </button>
              <button
                type="button"
                class="btn btn-ghost"
                onclick={() => void recorrectPage(page)}
                disabled={busy}
                aria-expanded={armedRecorrectPageId === page.pageId}
              >
                <Icon name="perspective" size={18} />{s.recorrect}
              </button>
              <button
                type="button"
                class="btn btn-ghost"
                onclick={() => {
                  if (ocrOpenPageId === page.pageId) {
                    ocrOpenPageId = null;
                    ocrAutoRun = false;
                  } else {
                    ocrOpenPageId = page.pageId;
                    ocrAutoRun = true;
                  }
                }}
                disabled={busy}
                aria-expanded={ocrOpenPageId === page.pageId}
              >
                <Icon name="document" size={18} />{s.recognizeText}
              </button>
              <button
                type="button"
                class="btn btn-ghost"
                onclick={() => {
                  armedDeletePageId = armedDeletePageId === page.pageId ? null : page.pageId;
                }}
                disabled={busy || item.pages.length <= 1}
                title={item.pages.length <= 1 ? s.deleteLastPageDisabled : undefined}
                aria-expanded={armedDeletePageId === page.pageId}
              >
                <Icon name="trash" size={18} />{s.deletePage}
              </button>
            </div>
            {#if armedRecorrectPageId === page.pageId}
              <div class="row-actions">
                <button
                  type="button"
                  class="btn btn-secondary"
                  onclick={() => void confirmRecorrect(page)}
                  disabled={busy}
                >
                  {s.replaceEditConfirm}
                </button>
                <button
                  type="button"
                  class="btn btn-ghost"
                  onclick={() => (armedRecorrectPageId = null)}
                  disabled={busy}
                >
                  {s.cancel}
                </button>
              </div>
            {/if}
            {#if armedDeletePageId === page.pageId}
              <div class="row-actions">
                <button
                  type="button"
                  class="btn btn-danger"
                  onclick={() => void removePage(page.pageId)}
                  disabled={busy}
                >
                  {s.deleteItemArmed}
                </button>
                <button
                  type="button"
                  class="btn btn-ghost"
                  onclick={() => (armedDeletePageId = null)}
                  disabled={busy}
                >
                  {s.cancel}
                </button>
              </div>
            {/if}
          </div>
        {/if}
        {#if ocrOpenPageId === page.pageId}
          {@const ocrSrc = resolveOcrSourcePath(page.files)}
          {#if ocrSrc}
            <OcrPanel
              targetId={page.pageId}
              srcPath={ocrSrc}
              autoRun={ocrAutoRun}
              onClose={() => {
                ocrOpenPageId = null;
                ocrAutoRun = false;
                // Manual save lands through the panel: reload the
                // chips (one bulk query, no item refresh needed).
                void refreshOcrLookup(item.batchId);
              }}
            />
          {/if}
        {/if}
        {#if editingPageId === page.pageId}
          {@const original = page.files.find((file) => file.role === "original")}
          {@const storedParams = pageParams[page.pageId]}
          {#if original && storedParams !== undefined}
            <PageEditor
              targetId={page.pageId}
              originalSrcPath={original.relPath}
              originalPreviewSrc={thumbs[original.relPath] ?? null}
              initialParamsJson={storedParams}
              hasEditedFile={edited !== undefined}
              storedFilter={edited?.filter ?? "original"}
              showFilter
              hasPrev={editingNeighbors.prevId !== null}
              hasNext={editingNeighbors.nextId !== null}
              prevLabel={s.prevPage}
              nextLabel={s.nextPage}
              onSwipeNavigate={(direction) => goEditingSibling(direction)}
              onClose={() => {
                const closedId = page.pageId;
                editingPageId = null;
                // Drop the cached params so reopening refetches the
                // stored edit, then show the new badge/revision.
                pageParams[page.pageId] = undefined;
                // S9d: a correction deferred while the editor owned this
                // page lands now (the refresh below picks it up).
                if (deferredPages.includes(closedId)) {
                  deferredPages = deferredPages.filter((id) => id !== closedId);
                }
                void (async () => {
                  await refresh();
                  await loadThumbs();
                })();
              }}
              persistEdited={(editedPath, filter) =>
                persistPageEdit(page.pageId, editedPath, filter)}
              removeEdited={() => resetPageEdit(page.pageId)}
            />
          {:else}
            <p class="loading" role="status">{s.loading}</p>
          {/if}
        {/if}
      </li>
    {/each}
  </ol>
  <FichaForm item={item} itemType="document" onSaved={() => void refresh()} />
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
      onMoved={(targetBatchId) => {
        moveOpen = false;
        // Point back at the NEW batch immediately instead of waiting
        // for the silent item refresh.
        window.location.hash = batchHash(targetBatchId);
      }}
      onClosed={() => (moveOpen = false)}
    />
  {/if}
  <ItemDelete
    itemId={item.id}
    revision={item.revision}
    batchId={item.batchId}
    label={s.deleteDocument}
    onDeleted={() => {
      // S9d: deleting the item drops every pending page job.
      for (const page of item.pages) cancelAutoCorrectFor(page.pageId);
      goBatch();
    }}
  />
  {#if viewer}
    <PhotoViewer
      src={viewer.src}
      alt={viewer.alt}
      closeLabel={s.closeViewer}
      loadingLabel={s.loading}
      onClose={() => (viewer = null)}
      editLabel={s.editPage}
      onEdit={() => {
        const id = viewer?.pageId;
        viewer = null;
        if (id) void openEditor(id);
      }}
      onPrev={viewerNeighbors.prevId !== null ? () => goViewerSibling(-1) : null}
      onNext={viewerNeighbors.nextId !== null ? () => goViewerSibling(1) : null}
      hasPrev={viewerNeighbors.prevId !== null}
      hasNext={viewerNeighbors.nextId !== null}
      prevLabel={s.prevPage}
      nextLabel={s.nextPage}
    />
  {/if}
</div>

<style>
  .doc {
    display: flex;
    flex-direction: column;
    gap: var(--sp-2);
  }

  .capture-btn {
    width: 100%;
  }

  /* Hero preview: each page grows to ~80% of the screen width,
     centered, aspect preserved and capped so the ficha and the actions
     stay usable; landscape narrows the frame instead. */
  .row.page-main.page-hero {
    flex-direction: column;
    align-items: stretch;
    min-height: 0;
  }

  .page-hero-frame {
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

  .page-hero-frame img {
    width: 100%;
    height: auto;
    max-height: 40dvh;
    object-fit: contain;
    display: block;
  }

  .page-hero-meta {
    display: flex;
    align-items: center;
    gap: var(--sp-3);
    width: 100%;
  }

  @media (orientation: landscape) {
    .page-hero-frame {
      width: 46%;
    }

    .page-hero-frame img {
      max-height: 56dvh;
    }
  }

  /* R9b: per-page «Más» menu (mirrors the batch-row overflow): the row
     stays clean and every action carries its short label. */
  .page-more {
    width: 100%;
  }

  .page-menu {
    display: grid;
    gap: var(--sp-1);
    padding-bottom: var(--sp-2);
  }

  .page-menu .row-actions {
    padding-bottom: 0;
  }

  /* Move up/down reuse the back chevron, rotated (Icon renders the svg). */
  .move-up > :global(svg) {
    transform: rotate(90deg);
  }

  .move-down > :global(svg) {
    transform: rotate(-90deg);
  }

  .pages-grid {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: var(--sp-2);
  }

  .pages-grid > li {
    min-width: 0;
  }

  .pages-grid :global(.page-hero-frame) {
    max-height: 180px;
  }
</style>
