<!-- I4 S12 (07 `s-doc`): Documento with «Contenido · Texto · Ficha» tabs.

  Contenido: page cards (Página i de N, orig/editada, Texto chip) with
  Subir/Bajar (existing reorder), Ver (viewer), Editar (touch editor)
  and a ⋯ BottomSheet page menu (Corregir automáticamente with replace
  confirm, Volver a sacar, Reconocer texto → Texto tab, Borrar página —
  last page protected, deferred with Deshacer). Texto: one OCR panel per
  page (copy, re-run, missing-model notice). Ficha: grouped FichaForm +
  move + named item delete (deferred, Deshacer, back to batch). -->
<script lang="ts">
  import { convertFileSrc } from "@tauri-apps/api/core";
  import { untrack } from "svelte";
  import { editorPreviewToFetch, missingPreviewRelPaths } from "./photo-viewer-nav";
  import { captureDocumentSession, capturePhoto, previewPhoto } from "./capture";
  import type { EditFilter } from "./image-edit";
  import {
    canDeletePage,
    canMoveDown,
    canMoveUp,
    movePage,
    pageLabel,
    validateReorder,
  } from "./document-pages";
  import { isRecordPending } from "./item-delete";
  import { neighborId, neighbors } from "./swipe-nav";
  import {
    dropPageParams,
    resolveDocViewerSrc,
  } from "./doc-viewer-nav";
  import { batchHash } from "./router";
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
    sessionAccuraciesList,
  } from "./gps";
  import { loadGpsEnabled } from "./settings";
  import { maybeEnqueueAutoOcr } from "./ocr-auto";
  import { buildOcrTextLookup, resolveOcrSourcePath } from "./ocr";
  import { sharedOcrQueue } from "./ocr-queue";
  import { formatItemDate, itemTypeLabel, metadataTitle, resolveItemTitle } from "./items";
  import PageEditor from "./PageEditor.svelte";
  import OcrPanel from "./OcrPanel.svelte";
  import PhotoViewer from "./PhotoViewer.svelte";
  import { resolveHeroPreviewUrl } from "./item-thumbs";
  import { subscribePending, schedulePendingDelete, type PendingRecord } from "./pending-deletes";
  import {
    addEdited,
    addPage,
    deletePage,
    getEditState,
    listBatches,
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

  /** I4 S12 (07 `s-doc` tabs): Contenido always mounts (editor/viewer
      overlays live here); Texto mounts per visit so panels reload saved
      text and the one-tap run fires; Ficha stays mounted (draft). */
  let tab = $state("contenido");
  let textoNonce = $state(0);
  /** Page menu sheet (07 `ov-page-menu`): the open page id, null closed. */
  let pageMenuId = $state<string | null>(null);
  /** Texto tab one-tap run target (set by the page menu «Reconocer»). */
  let ocrAutoTarget = $state<string | null>(null);
  /** Pending deferred deletes (S14): pages hide while pending. */
  let pendingList = $state<PendingRecord[]>([]);

  $effect(() => subscribePending((records) => {
    pendingList = records;
  }));

  const visiblePages = $derived(
    item.pages.filter((page) => !isRecordPending(pendingList, "page", page.pageId)),
  );

  // A pending page settling (expiry deleted it, undo restored it) shows
  // stale cards until the next refresh: reload silently on every change.
  let lastPendingKey: string | null = $state(null);
  $effect(() => {
    const key = pendingList.map((record) => `${record.kind}:${record.id}`).join(",");
    if (lastPendingKey === null) {
      lastPendingKey = key;
      return;
    }
    if (key === lastPendingKey) return;
    lastPendingKey = key;
    void refresh();
  });

  /** Display title for the named delete («Borrar «Acta 014»»). */
  const itemTitle = $derived(resolveItemTitle(item.itemType, metadataTitle(item.metadata), lang));

  const tabs = [
    { id: "contenido", label: s.tabContent },
    { id: "texto", label: s.tabText },
    { id: "ficha", label: s.fichaTitle },
  ];

  function selectTab(id: string): void {
    tab = id;
    if (id === "texto") {
      // Remount the panels so saved text (possibly from a background
      // run) reloads; the one-tap target only fires on this visit.
      textoNonce += 1;
    } else {
      ocrAutoTarget = null;
    }
  }

  /** Page menu «Reconocer texto»: close the sheet, jump to the Texto
      tab and one-tap run that page's panel (saved text just shows). */
  function gotoPageOcr(pageId: string): void {
    pageMenuId = null;
    armedRecorrectPageId = null;
    ocrAutoTarget = pageId;
    textoNonce += 1;
    tab = "texto";
  }

  const menuIndex = $derived(visiblePages.findIndex((page) => page.pageId === pageMenuId));
  const menuPage = $derived(menuIndex >= 0 ? visiblePages[menuIndex] : null);

  function closePageMenu(): void {
    pageMenuId = null;
    armedRecorrectPageId = null;
  }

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
  let error = $state<string | null>(null);
  let moveOpen = $state(false);
  let gpsNotice = $state<string | null>(null);
  let editingPageId = $state<string | null>(null);
  /** S9d: «done» events that arrived while the editor owned the page.
   * The editor close already refreshes, so this only records intent. */
  let deferredPages = $state<string[]>([]);
  /** Persisted edit params per page (`undefined` = not fetched yet). */
  let pageParams = $state<Record<string, string | null | undefined>>({});
  /** R9e: armed «Reemplaza la edición actual» per page (two-tap confirm
   * for re-running the auto-correct over a manual edit). */
  let armedRecorrectPageId = $state<string | null>(null);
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
      // I8 (c): the destination batch travels so the camera top bar
      // shows «va a {lote}»; unknown keeps the mode pill only.
      const batchName = await listBatches()
        .then((rows) => rows.find((batch) => batch.id === item.batchId)?.name ?? null)
        .catch(() => null);
      const session = await captureDocumentSession(gpsEnabled, getLang(), batchName);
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
    // The retake runs from the open page sheet: close it so the
    // new page (appended at the end) does not inherit a stale sheet.
    closePageMenu();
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

  /** I4 S14: page delete is deferred — the card hides immediately via
      `isPending`, the snackbar offers «Deshacer» for 10 s, and the real
      `deletePage` runs on expiry (undo restores the untouched page). */
  async function schedulePageDelete(page: PageDetail, index: number): Promise<void> {
    // T37: the guard and the label use the visible (non-pending) count —
    // with pending pages the last visible one stays protected.
    if (busy || !canDeletePage(visiblePages.length)) return;
    busy = true;
    error = null;
    const pageId = page.pageId;
    const name = pageLabel(index, visiblePages.length, lang);
    try {
      closePageMenu();
      if (editingPageId === pageId) editingPageId = null;
      // Drop its cached edit params so a reopened editor for another
      // page never reads the gone page's stored state.
      pageParams = dropPageParams(pageParams, pageId);
      await schedulePendingDelete("page", pageId, name, async () => {
        // S9d: a deleted page drops its pending correction job first.
        cancelAutoCorrectFor(pageId);
        await deletePage(pageId);
        await refresh();
      });
    } catch (failure) {
      error = message(failure);
    } finally {
      busy = false;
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
    closePageMenu();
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

  async function openEditor(pageId: string): Promise<void> {
    if (editingPageId === pageId) {
      editingPageId = null;
      return;
    }
    // S9d: the editor now owns the params; the «corregida» chip goes.
    clearAutoCorrectFor(pageId);
    editingPageId = pageId;
    closePageMenu();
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
  <Tabs {tabs} active={tab} label={s.docSections} onSelect={selectTab} />
  <div role="tabpanel" id="contenido-panel" aria-labelledby="tab-contenido" hidden={tab !== "contenido"}>
    <p class="meta">
      {itemTypeLabel(item.itemType, lang)} · {formatItemDate(item.capturedAt)}
    </p>
    <button
      type="button"
      class="btn btn-primary block capture-btn"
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
    <h2 class="eyebrow">{s.documentPages}</h2>
    <ol class="cards">
      {#each visiblePages as page, index (page.pageId)}
        {@const edited = page.files.find((file) => file.role === "edited")}
        {@const heroUrl = resolveHeroPreviewUrl(page.files, thumbs, null, previewFailed)}
        {@const label = pageLabel(index, visiblePages.length, lang)}
        {@const badge = edited ? s.editedBadge : s.originalBadge}
        <li class="pagecard">
          <div class="phead">
            <span class="thumb" aria-hidden="true">
              {#if heroUrl}
                <img src={heroUrl} alt="" loading="lazy" />
              {:else}
                <Icon name="document" size={24} />
              {/if}
            </span>
            <span class="pmeta">
              <b>{label}</b>
              <span class="chiprow">
                <Chip
                  variant={edited ? "ok" : "neutral"}
                  icon={edited ? "check" : "document"}
                  text={badge}
                />
                {#if ocrLookup.hasText(page.pageId)}
                  <span role="status" aria-label={s.ocrTextBadgeLabel}>
                    <Chip variant="ok" icon="check" text={s.ocrTextBadge} />
                  </span>
                {/if}
                {#if autoCorrectStatuses.get(page.pageId) === "working"}
                  <Chip variant="neutral" text={s.autoCorrecting} />
                {:else if autoCorrectStatuses.get(page.pageId) === "done"}
                  <Chip variant="ok" icon="check" text={s.autoCorrected} />
                {/if}
              </span>
            </span>
            <button
              type="button"
              class="icon-btn"
              onclick={() => (pageMenuId = page.pageId)}
              disabled={busy}
              aria-label={s.moreOptions}
              aria-haspopup="dialog"
            >
              <Icon name="dots" size={20} />
            </button>
          </div>
          <div class="pacts">
            <button
              type="button"
              class="icon-btn"
              onclick={() => void move(page.pageId, -1)}
              disabled={busy || !canMoveUp(pageIds(), page.pageId)}
              aria-label={s.moveUp}
              title={s.moveUp}
            >
              <Icon name="up" size={20} />
            </button>
            <button
              type="button"
              class="icon-btn"
              onclick={() => void move(page.pageId, 1)}
              disabled={busy || !canMoveDown(pageIds(), page.pageId)}
              aria-label={s.moveDown}
              title={s.moveDown}
            >
              <Icon name="down-arr" size={20} />
            </button>
            <button
              type="button"
              class="btn btn-ghost"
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
              {s.viewPhoto}
            </button>
            <button
              type="button"
              class="btn btn-secondary"
              onclick={() => void openEditor(page.pageId)}
              disabled={busy}
            >
              {s.editPage}
            </button>
          </div>
        </li>
      {/each}
    </ol>
    <button
      type="button"
      class="btn btn-ghost block capture-btn"
      onclick={() => (moveOpen = !moveOpen)}
      aria-expanded={moveOpen}
      disabled={busy}
    >
      <Icon name="dots" size={20} />{s.moveItem}
    </button>
  </div>
  {#if tab === "texto"}
    {#key textoNonce}
      <div role="tabpanel" id="texto-panel" aria-labelledby="tab-texto">
        {#each visiblePages as page, index (page.pageId)}
          {@const ocrSrc = resolveOcrSourcePath(page.files)}
          {@const label = pageLabel(index, visiblePages.length, lang)}
          <section class="ocr-section" aria-label={label}>
            <h3 class="eyebrow">{label}</h3>
            {#if ocrSrc}
              <OcrPanel
                targetId={page.pageId}
                srcPath={ocrSrc}
                autoRun={ocrAutoTarget === page.pageId}
                closable={false}
                onClose={() => {}}
              />
            {/if}
          </section>
        {/each}
      </div>
    {/key}
  {/if}
  <div role="tabpanel" id="ficha-panel" aria-labelledby="tab-ficha" hidden={tab !== "ficha"}>
    <FichaForm item={item} itemType="document" onSaved={() => void refresh()} />
    <h2 class="eyebrow eyebrow-danger">{s.dangerZone}</h2>
    <ItemDelete
      itemId={item.id}
      revision={item.revision}
      batchId={item.batchId}
      label={s.deleteDocument}
      title={itemTitle}
      beforeDelete={() => {
        // S9d: deleting the item drops every pending page job now
        // (the deferred run would land on a gone item otherwise).
        for (const page of item.pages) cancelAutoCorrectFor(page.pageId);
      }}
      onDeleted={goBatch}
    />
  </div>
  <!-- I4 S12 (07 `ov-page-menu`): one sheet for the open page. -->
  <BottomSheet
    open={pageMenuId !== null}
    label={menuPage ? pageLabel(menuIndex, visiblePages.length, lang) : s.moreOptions}
    onClose={closePageMenu}
  >
    {#if menuPage}
      {@const sheetPage = menuPage}
      {@const sheetIndex = menuIndex}
      {@const sheetLabel = pageLabel(sheetIndex, visiblePages.length, lang)}
      <h3 class="sheet-title">{sheetLabel}</h3>
      <div class="sheet-actions">
        <button
          type="button"
          class="btn btn-secondary block"
          onclick={() => void recorrectPage(sheetPage)}
          disabled={busy}
          aria-expanded={armedRecorrectPageId === sheetPage.pageId}
        >
          <Icon name="perspective" size={18} />{s.recorrect}
        </button>
        {#if armedRecorrectPageId === sheetPage.pageId}
          <div class="row-actions">
            <button
              type="button"
              class="btn btn-secondary"
              onclick={() => void confirmRecorrect(sheetPage)}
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
        <button
          type="button"
          class="btn btn-secondary block"
          onclick={() => void retakePage()}
          disabled={busy}
        >
          <Icon name="photo" size={18} />{s.retakePage}
        </button>
        <button
          type="button"
          class="btn btn-secondary block"
          onclick={() => gotoPageOcr(sheetPage.pageId)}
          disabled={busy}
        >
          <Icon name="document" size={18} />{s.recognizeText}
        </button>
        <button
          type="button"
          class="btn btn-danger block"
          onclick={() => void schedulePageDelete(sheetPage, sheetIndex)}
          disabled={busy || !canDeletePage(visiblePages.length)}
          title={!canDeletePage(visiblePages.length) ? s.deleteLastPageDisabled : undefined}
        >
          <Icon name="trash" size={18} />{s.deletePage}
        </button>
        {#if !canDeletePage(visiblePages.length)}
          <p class="hint" role="note">{s.deleteLastPageDisabled}</p>
        {/if}
        <button
          type="button"
          class="btn btn-ghost block"
          onclick={closePageMenu}
        >
          {s.cancel}
        </button>
      </div>
    {/if}
  </BottomSheet>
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
        // Point back at the NEW batch immediately instead of waiting
        // for the silent item refresh.
        window.location.hash = batchHash(targetBatchId);
      }}
      onClosed={() => (moveOpen = false)}
    />
  </BottomSheet>
  {#if editingPageId}
    {@const editPage = item.pages.find((candidate) => candidate.pageId === editingPageId)}
    {@const original = editPage?.files.find((file) => file.role === "original")}
    {@const storedParams = pageParams[editingPageId]}
    {@const editedFile = editPage?.files.find((file) => file.role === "edited")}
    {#if editPage && original && storedParams !== undefined}
      <PageEditor
        targetId={editPage.pageId}
        originalSrcPath={original.relPath}
        originalPreviewSrc={thumbs[original.relPath] ?? null}
        initialParamsJson={storedParams}
        hasEditedFile={editedFile !== undefined}
        storedFilter={editedFile?.filter ?? "original"}
        showFilter
        hasPrev={editingNeighbors.prevId !== null}
        hasNext={editingNeighbors.nextId !== null}
        prevLabel={s.prevPage}
        nextLabel={s.nextPage}
        onSwipeNavigate={(direction) => goEditingSibling(direction)}
        onClose={() => {
          const closedId = editPage.pageId;
          editingPageId = null;
          // Drop the cached params so reopening refetches the
          // stored edit, then show the new badge/revision.
          pageParams[editPage.pageId] = undefined;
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
          persistPageEdit(editPage.pageId, editedPath, filter)}
        removeEdited={() => resetPageEdit(editPage.pageId)}
      />
    {:else}
      <p class="loading" role="status">{s.loading}</p>
    {/if}
  {/if}
  {#if viewer}
    <PhotoViewer
      src={viewer.src}
      alt={viewer.alt}
      closeLabel={s.closeViewer}
      loadingLabel={s.loading}
      zoomInLabel={s.zoomIn}
      zoomOutLabel={s.zoomOut}
      zoomResetLabel={s.zoomReset}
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

  .ocr-section {
    display: flex;
    flex-direction: column;
    gap: var(--sp-1);
    margin-bottom: var(--sp-2);
  }
</style>
