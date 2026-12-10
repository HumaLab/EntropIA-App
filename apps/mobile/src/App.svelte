<script lang="ts">
  import { onMount } from "svelte";
  import { getVersion } from "@tauri-apps/api/app";
  import { convertFileSrc } from "@tauri-apps/api/core";
  import { hashFor, itemRoute, parseHash, selectBatchSummary, type Route } from "./lib/router";
  import {
    BATCH_NAME_MAX,
    batchInitials,
    formatBatchCount,
    formatBatchDate,
    formatItemCount,
    formatNameCounter,
    formatSpace,
    validateBatchName,
  } from "./lib/batches";
  import {
    formatItemDate,
    itemStateLabel,
    itemTypeLabel,
    resolveItemTitle,
  } from "./lib/items";
  import DocumentScreen from "./lib/DocumentScreen.svelte";
  import InterviewScreen from "./lib/InterviewScreen.svelte";
  import PhotoScreen from "./lib/PhotoScreen.svelte";
  import BatchOcr from "./lib/BatchOcr.svelte";
  import ExportScreen from "./lib/ExportScreen.svelte";
  import SettingsScreen from "./lib/SettingsScreen.svelte";
  import Logo from "./lib/ui/Logo.svelte";
  import Icon, { type IconName } from "./lib/ui/Icon.svelte";
  import TopBar from "./lib/ui/TopBar.svelte";
  import Snackbar from "./lib/ui/Snackbar.svelte";
  import BottomSheet from "./lib/ui/BottomSheet.svelte";
  import Chip from "./lib/ui/Chip.svelte";
  import BottomCaptureBar from "./lib/ui/BottomCaptureBar.svelte";
  import PermissionScreen from "./lib/PermissionScreen.svelte";
  import { listPending, recoverPendingDeletes, subscribePending, visibleCountForBatch, type PendingRecord } from "./lib/pending-deletes";
  import { isRecordPending } from "./lib/item-delete";
  import { deleteModel } from "./lib/models";
  import { deletionSucceeded } from "./lib/models-download";
  import { getLang, stringsFor, subscribeLang, type Lang } from "./lib/i18n";
  import { initTheme } from "./lib/theme";
  import { friendlyBackendError } from "./lib/errors";
  import {
    ensureAutoCorrectDocumentsDefault,
    loadFichaDefaultsForm,
    loadGpsEnabled,
    loadLanguage,
  } from "./lib/settings";
  import { buildNewItemDefaults } from "./lib/defaults";
  import { currentLocation, thumbnailPhoto } from "./lib/capture";
  import { formatApproxNotice } from "./lib/gps";
  import {
    bulkNoticeKey,
    formatBulkDeletedNotice,
    parseBulkNotice,
  } from "./lib/export";
  import { captureFirstDocument, captureFirstPhotos, documentCapturedAt } from "./lib/first-capture";
  import { burstReturnRoute, createPhotoBurstItems } from "./lib/photo-burst";
  import {
    QUICK_BATCH_SETTING_KEY,
    quickBatchName,
    resolveQuickBatchId,
  } from "./lib/quick-batch";
  import {
    enqueueAutoCorrect,
    onAutoCorrectDone,
    repairBogusAutoTrims,
  } from "./lib/auto-correct";
  import { maybeEnqueueAutoOcr } from "./lib/ocr-auto";
  import { buildOcrTextLookup, resolveOcrSourcePath } from "./lib/ocr";
  import { sharedOcrQueue } from "./lib/ocr-queue";
  import { isCancelled } from "./lib/items";
  import { LIST_THUMB_MAX_DIMENSION } from "./lib/photo-viewer-math";
  import { isPreviewableType } from "./lib/item-thumbs";
  import {
    BATCH_DETAIL_CONCURRENCY,
    buildPageCounts,
    fetchBatchDetails,
    mapSettledWithConcurrency,
    selectBatchThumbRelPath,
    type BatchDetailLike,
  } from "./lib/batch-load";
  import {
    addPage,
    registerFile,
    createBatch,
    createItem,
    deleteBatch,
    deleteItem,
    deletePage,
    getItem,
    getSetting,
    listBatches,
    listItems,
    listOcrTargets,
    renameBatch,
    setSetting,
    type BatchSummary,
    type ItemDetail,
    type ItemSummary,
    type OcrTarget,
  } from "./lib/store";

  // I1 S13 theme: unsubscribe for the OS-scheme watcher (see initTheme).
  let stopThemeWatch: (() => void) | null = null;

  // Reactive language: `s` follows the runtime switch, and the keyed
  // content below remounts screens (they read `currentStrings()` once).
  let langCur = $state<Lang>(getLang());
  const s = $derived(stringsFor(langCur));

  function message(error: unknown): string {
    return friendlyBackendError(error, langCur);
  }

  // Displayed in the Lotes header. Falls back to a placeholder until the
  // Tauri bridge answers (e.g. plain `vite dev` without the shell).
  let appVersion = $state("…");
  let route = $state<Route>({ screen: "cover" });

  // Lotes screen.
  let batches = $state<BatchSummary[]>([]);
  let batchesLoading = $state(true);
  let batchesError = $state<string | null>(null);
  let newName = $state("");
  let newNameCount = $derived(Array.from(newName).length);
  let createError = $state<string | null>(null);
  let creating = $state(false);
  let batchNameInput = $state<HTMLInputElement | null>(null);
  // I3 S12 lote menu (BottomSheet): which batch it edits, whether the
  // rename form shows, and whether the empty-batch delete is armed
  // (two taps = the S14 confirmation lots keep).
  let openMenuId = $state<string | null>(null);
  let editingId = $state<string | null>(null);
  let editName = $state("");
  let editError = $state<string | null>(null);
  let sheetArmed = $state(false);
  let rowBusy = $state(false);
  let renameInput = $state<HTMLInputElement | null>(null);

  // Revealing the rename form moves focus into it (the gesture that
  // opened the sheet counts, so the keyboard follows on real devices;
  // E2E then edits the focused input without tapping it).

  // R10 S10 cover: quick-capture shortcuts into «Capturas rápidas».
  let quickBusy = $state(false);
  let quickError = $state<string | null>(null);
  let quickNotice = $state<string | null>(null);
  // Settings remember where they were opened from (cover or batches)
  // so their back button returns there.
  let settingsReturn = $state<Route>({ screen: "cover" });

  // Lote screen.
  let batchDetail = $state<BatchSummary | null>(null);
  let items = $state<ItemSummary[]>([]);
  let pageCounts = $state<Record<string, number>>({});
  let batchLoading = $state(false);
  let batchError = $state<string | null>(null);
  let itemBusy = $state(false);
  let captureNotice = $state<string | null>(null);
  // I6 S12: a camera-denied capture renders the reusable denied
  // screen (instead of only the banner) in the batch body below.
  let captureDenied = $state(false);
  let bulkNotice = $state<{ count: number; packageCreatedAt: string } | null>(null);
  // Batch rows show the cached 512 px thumbnail (edited when present)
  // inside the same fixed box as the type icon: rows never jump while
  // an image loads, and keep the icon on error/missing. Filled lazily
  // after the list loads; `thumbsToken` drops stale batches.
  let batchThumbs = $state<Record<string, string>>({});
  let batchThumbFailed = $state<Record<string, boolean>>({});
  let thumbsToken = 0;
  // R13 S7 «Texto» chip: one bulk read per batch view refresh (cheap
  // single query, never per-item). `batchPageIds` maps document items
  // to their page ids so the lookup can tell documents apart from
  // photos; the derived lookup answers every row from `ocrTargets`.
  let ocrTargets = $state<OcrTarget[]>([]);
  let batchPageIds = $state<Record<string, string[]>>({});
  const ocrLookup = $derived(buildOcrTextLookup(ocrTargets));

  // I4 S14: deferred deletes hide behind `pendingList` until expiry,
  // undo or recovery settles them. The batch list filters them out;
  // a settling change refreshes the open batch silently (see onMount).
  let pendingList = $state<PendingRecord[]>([]);
  const visibleItems = $derived(
    items.filter((row) => !isRecordPending(pendingList, "item", row.id)),
  );
  /** T37: pending item deletes (any batch) to subtract from backend counts. */
  const pendingItemCount = $derived(
    pendingList.filter((record) => record.kind === "item").length,
  );

  // Item placeholder screens.
  let openItem = $state<ItemDetail | null>(null);
  let openItemLoading = $state(false);

  // Monotonic token so a slow load cannot overwrite a newer route.
  let loadToken = 0;
  /**
   * Separate token for silent background refreshes: they must never
   * cancel a navigation load. Sharing `loadToken` let an auto-correct
   * «done» arriving mid-swipe invalidate the sibling `getItem`, so the
   * viewer stayed on the old photo (route/item mismatch, next swipe
   * retargeted the old neighbors). Silent refreshes only guard against
   * each other and check the live route before applying.
   */
  let silentToken = 0;

  // I3 S12 review chips: provisional state per previewable row (the
  // details are already loaded for page counts and thumbs). Interviews
  // carry no detail here and keep their consent-state chip; rows whose
  // detail failed to load show no review chip. `true` = reviewed.
  let reviewed = $state<Record<string, boolean>>({});

  function buildReviewMap(
    rows: ItemSummary[],
    details: ReadonlyMap<string, ItemDetail | null>,
  ): Record<string, boolean> {
    const out: Record<string, boolean> = {};
    for (const row of rows) {
      const detail = details.get(row.id);
      if (detail && Array.isArray(detail.provisionalFields)) {
        out[row.id] = detail.provisionalFields.length === 0;
      }
    }
    return out;
  }

  function iconFor(itemType: string): IconName {
    if (itemType === "document") return "document";
    if (itemType === "photo") return "photo";
    if (itemType === "interview") return "interview";
    return "info";
  }

  const menuBatch = $derived(
    batches.find((batch) => batch.id === openMenuId) ??
      (batchDetail && batchDetail.id === openMenuId ? batchDetail : null),
  );

  /** I3 S12: open the lote BottomSheet (list rows and the detail ⋯). */
  function openMenu(batch: { id: string; name: string }): void {
    openMenuId = batch.id;
    editingId = null;
    editError = null;
    editName = batch.name;
    sheetArmed = false;
  }

  $effect(() => {
    if (editingId !== null) renameInput?.focus();
  });

  /** The sheet is modal: any navigation closes it. */
  function closeMenu(): void {
    openMenuId = null;
    editingId = null;
    editError = null;
    sheetArmed = false;
  }

  /**
   * T37: wait until no pending item delete attributes to `batchId`
   * (bounded 12 s: covers the 10 s Deshacer window). The batch delete
   * reads the batch as empty while they are pending, so it must not
   * hit the backend guard before they settle.
   */
  async function waitForBatchEmpty(batchId: string): Promise<void> {
    const start = Date.now();
    for (;;) {
      const pending = listPending().some(
        (record) => record.kind === "item" && record.batchId === batchId,
      );
      if (!pending) return;
      if (Date.now() - start > 12000) return;
      await new Promise<void>((resolve) => setTimeout(resolve, 250));
    }
  }

  function validationMessage(raw: string): string | null {
    const error = validateBatchName(raw);
    if (error === "empty") return s.batchNameEmpty;
    if (error === "tooLong") return s.batchNameTooLong;
    return null;
  }

  async function loadBatches(): Promise<void> {
    const token = ++loadToken;
    batchesLoading = true;
    batchesError = null;
    try {
      const rows = await listBatches();
      if (token !== loadToken) return;
      batches = rows;
    } catch (error) {
      if (token !== loadToken) return;
      batchesError = message(error);
    } finally {
      if (token === loadToken) batchesLoading = false;
    }
  }

  async function loadBatch(batchId: string): Promise<void> {
    const token = ++loadToken;
    batchLoading = true;
    batchError = null;
    batchDetail = null;
    items = [];
    pageCounts = {};
    bulkNotice = null;
    batchThumbs = {};
    batchThumbFailed = {};
    ocrTargets = [];
    batchPageIds = {};
    reviewed = {};
    thumbsToken += 1;
    try {
      const [summaries, rows, noticeRaw] = await Promise.all([
        listBatches(),
        listItems(batchId),
        getSetting(bulkNoticeKey(batchId)).catch(() => null),
      ]);
      if (token !== loadToken) return;
      batchDetail = selectBatchSummary(summaries, batchId);
      items = rows;
      bulkNotice = parseBulkNotice(noticeRaw);
      // T15 P2 single pass: one getItem per previewable row, reused for
      // the document page counts and the row thumbnails. Per-row
      // failures settle to null (placeholder kept) with bounded
      // concurrency instead of failing the whole batch.
      const needed = rows.filter((row) => isPreviewableType(row.itemType));
      const details = await fetchBatchDetails(needed, getItem);
      if (token !== loadToken) return;
      pageCounts = buildPageCounts(rows, details);
      batchPageIds = Object.fromEntries(
        rows
          .filter((row) => row.itemType === "document")
          .map((row) => [row.id, (details.get(row.id)?.pages ?? []).map((p) => p.pageId)]),
      );
      reviewed = buildReviewMap(rows, details);
      // R13 S7: one bulk OCR read for the whole batch view (the
      // «Texto» chips). A failure keeps the previous lookup.
      try {
        const targets = await listOcrTargets(batchId);
        if (token !== loadToken) return;
        ocrTargets = targets;
      } catch {
        if (token !== loadToken) return;
      }
      if (token !== loadToken) return;
      thumbsToken += 1;
      const thumbsMine = thumbsToken;
      void fillBatchThumbs(rows, details, thumbsMine);
    } catch (error) {
      if (token !== loadToken) return;
      batchError = message(error);
    } finally {
      if (token === loadToken) batchLoading = false;
    }
  }

  /**
   * Batch-row thumbnails from the SAME shared details the page counts
   * use (no second getItem per row). Best-effort per row with bounded
   * concurrency: rows keep the type icon until their image arrives, and
   * keep it on any error (no bridge in `vite dev`, missing file).
   * Interviews keep the icon. `token` drops fills from a stale batch.
   */
  async function fillBatchThumbs(
    rows: ItemSummary[],
    details: ReadonlyMap<string, BatchDetailLike | null>,
    token: number,
  ): Promise<void> {
    const pending = rows.filter((row) => {
      if (!isPreviewableType(row.itemType)) return false;
      if (batchThumbs[row.id] || batchThumbFailed[row.id]) return false;
      return selectBatchThumbRelPath(row, details.get(row.id) ?? null) !== null;
    });
    const settled = await mapSettledWithConcurrency(
      pending,
      BATCH_DETAIL_CONCURRENCY,
      async (row) => {
        try {
          const relPath = selectBatchThumbRelPath(row, details.get(row.id) ?? null);
          if (!relPath) return { id: row.id, path: null as string | null };
          const info = await thumbnailPhoto(relPath, LIST_THUMB_MAX_DIMENSION);
          return { id: row.id, path: convertFileSrc(info.path) as string | null };
        } catch {
          return { id: row.id, path: null as string | null };
        }
      },
    );
    for (const entry of settled) {
      if (token !== thumbsToken) return;
      if (entry.status !== "fulfilled" || !entry.value.path) {
        if (entry.status === "fulfilled") {
          batchThumbFailed = { ...batchThumbFailed, [entry.value.id]: true };
        }
        continue;
      }
      batchThumbs = { ...batchThumbs, [entry.value.id]: entry.value.path };
    }
  }

  async function dismissBulkNotice(batchId: string): Promise<void> {
    bulkNotice = null;
    try {
      await setSetting(bulkNoticeKey(batchId), "");
    } catch {
      // The notice is already hidden locally; a storage failure keeps
      // it hidden until the next bulk delete writes a new value.
    }
  }

  async function loadItem(itemId: string): Promise<void> {
    const token = ++loadToken;
    // Sibling navigation (photo swipe) keeps the current item mounted
    // so an open viewer/editor survives; the fresh detail swaps in on
    // arrival. Initial opens still show the loading state below.
    openItemLoading = true;
    try {
      const detail = await getItem(itemId);
      if (token !== loadToken) return;
      openItem = detail;
    } catch {
      if (token !== loadToken) return;
      openItem = null;
    } finally {
      if (token === loadToken) openItemLoading = false;
    }
  }

  /**
   * S9d live refresh: silent item reload for background auto-correct
   * completions. Unlike `loadItem` (initial navigation, with a loading
   * state that unmounts the screen), this keeps the open screen mounted
   * so scroll position and an open editor survive; the screens own the
   * defer decision and call this only when no editor owns the target.
   */
  async function refreshOpenItemSilent(itemId: string): Promise<void> {
    const token = ++silentToken;
    try {
      const detail = await getItem(itemId);
      if (token !== silentToken) return;
      if (
        route.screen !== "document" &&
        route.screen !== "photo" &&
        route.screen !== "interview"
      )
        return;
      if (route.itemId !== itemId) return;
      openItem = detail;
    } catch {
      // Background refresh keeps the old data; the next explicit
      // refresh retries.
    }
  }

  /**
   * R13 S7 live refresh for the «Texto» chips: queue events (batch
   * run, automatic background completions) reload the bulk OCR lookup
   * with one query, coalesced while one is in flight so a batch run
   * of N targets costs ~1 query instead of N.
   */
  let ocrReloadPending: string | null = null;
  let ocrReloadRunning = false;
  async function reloadOcrLookupSilent(batchId: string): Promise<void> {
    const token = ++silentToken;
    try {
      const targets = await listOcrTargets(batchId);
      if (token !== silentToken) return;
      if (route.screen !== "batch" || route.batchId !== batchId) return;
      ocrTargets = targets;
    } catch {
      // Background refresh keeps the old lookup.
    }
  }
  function queueOcrReload(batchId: string): void {
    ocrReloadPending = batchId;
    if (ocrReloadRunning) return;
    ocrReloadRunning = true;
    void (async () => {
      while (ocrReloadPending !== null) {
        const next = ocrReloadPending;
        ocrReloadPending = null;
        await reloadOcrLookupSilent(next);
      }
      ocrReloadRunning = false;
    })();
  }

  /**
   * S9d live refresh for the batch detail list: re-list items and page
   * counts in place (no loading state, no scroll loss). Row thumbnails
   * refill for new items, and the header summary follows live so a
   * burst return (unchanged hash, no loader) still shows fresh counts.
   */
  async function refreshBatchSilent(batchId: string): Promise<void> {
    const token = ++silentToken;
    try {
      // The burst flow returns to an unchanged hash, so no loader runs:
      // refresh the header summary live too (Rust computes COUNT/SUM).
      const [summaries, rows] = await Promise.all([listBatches(), listItems(batchId)]);
      if (token !== silentToken) return;
      if (route.screen !== "batch" || route.batchId !== batchId) return;
      batchDetail = selectBatchSummary(summaries, batchId);
      items = rows;
      // T15 P2: the same single pass as loadBatch — one getItem per
      // previewable row, per-row failures keep the old count/placeholder.
      const needed = rows.filter((row) => isPreviewableType(row.itemType));
      const details = await fetchBatchDetails(needed, getItem);
      if (token !== silentToken) return;
      if (route.screen !== "batch" || route.batchId !== batchId) return;
      pageCounts = buildPageCounts(rows, details, pageCounts);
      reviewed = buildReviewMap(rows, details);
      batchPageIds = Object.fromEntries(
        rows
          .filter((row) => row.itemType === "document")
          .map((row) => [row.id, (details.get(row.id)?.pages ?? []).map((p) => p.pageId)]),
      );
      // R13 S7: the silent list refresh reloads the bulk OCR lookup
      // too (one query, same route guards as the counts above).
      try {
        const targets = await listOcrTargets(batchId);
        if (token !== silentToken) return;
        if (route.screen !== "batch" || route.batchId !== batchId) return;
        ocrTargets = targets;
      } catch {
        // Background refresh keeps the old lookup.
      }
      thumbsToken += 1;
      void fillBatchThumbs(rows, details, thumbsToken);
    } catch {
      // Background refresh keeps the old list.
    }
  }

  function loadRoute(next: Route): void {
    switch (next.screen) {
      case "cover":
        // I3 S12: the cover shows real totals (lotes sublabel, offline
        // banner), so it loads the same list as the Lotes screen.
        void loadBatches();
        break;
      case "batches":
        void loadBatches();
        break;
      case "batch":
      case "export":
        void loadBatch(next.batchId);
        break;
      case "document":
      case "photo":
      case "interview":
        void loadItem(next.itemId);
        break;
      case "settings":
        break;
    }
  }

  function go(next: Route): void {
    window.location.hash = hashFor(next);
  }

  function syncFromHash(): void {
    closeMenu();
    captureDenied = false;
    route = parseHash(window.location.hash);
    loadRoute(route);
  }

  /**
   * I6 S12: camera-denied capture failures render the denied screen.
   * Matches the native reject ("Permiso de cámara denegado") and its
   * friendly mapping in both languages, never a generic capture error.
   */
  function isCameraDeniedFailure(failure: unknown): boolean {
    const raw = failure instanceof Error ? failure.message : String(failure ?? "");
    return /c[aá]mara.*denegad|Camera permission denied/i.test(`${raw} ${message(failure)}`);
  }

  async function submitCreate(): Promise<void> {
    const invalid = validationMessage(newName);
    createError = invalid;
    if (invalid || creating) return;
    creating = true;
    try {
      const batch = await createBatch(newName.trim());
      newName = "";
      createError = null;
      await loadBatches();
      go({ screen: "batch", batchId: batch.id });
    } catch (error) {
      createError = message(error);
    } finally {
      creating = false;
    }
  }

  function beginRename(batch: { id: string; name: string }): void {
    editingId = batch.id;
    editName = batch.name;
    editError = null;
    sheetArmed = false;
  }

  async function submitRename(id: string): Promise<void> {
    const invalid = validationMessage(editName);
    editError = invalid;
    if (invalid || rowBusy) return;
    rowBusy = true;
    try {
      const renamed = await renameBatch(id, editName.trim());
      // Follow a rename done from the detail ⋯ so its header follows.
      if (batchDetail && batchDetail.id === id) {
        batchDetail = { ...batchDetail, name: renamed.name };
      }
      closeMenu();
      editName = "";
      await loadBatches();
    } catch (error) {
      editError = message(error);
    } finally {
      rowBusy = false;
    }
  }

  /**
   * I3 S12/S14: empty-batch delete, called only on the second (armed)
   * tap. The button arms first («Tocá de nuevo para borrar»), so the
   * confirmation lots keep is the control itself; a failure surfaces
   * inside the open sheet.
   */
  async function submitDelete(id: string): Promise<void> {
    if (rowBusy) return;
    rowBusy = true;
    try {
      // T37: the batch reads empty while its item deletes are pending
      // (the guard above filters them) — wait for them to settle
      // (bounded) so the backend empty-guard agrees with the visible
      // count. A timeout falls through to the backend refusal below.
      await waitForBatchEmpty(id);
      await deleteBatch(id);
      closeMenu();
      if (
        (route.screen === "batch" || route.screen === "export") &&
        route.batchId === id
      ) {
        go({ screen: "batches" });
      } else {
        await loadBatches();
      }
    } catch (error) {
      // Surface the failure inside the open sheet (it stays open so
      // the message stays visible).
      editingId = id;
      editError = message(error);
    } finally {
      rowBusy = false;
    }
  }

  /**
   * Shared capture pipeline (R10 S10): the batch screen and the cover
   * quick shortcuts run the exact same flow — first capture, R6 defaults
   * with numbered titles, GPS, R9 auto-correct. Returns the route to open
   * (`null` when the capture was cancelled) plus whether the GPS fix was
   * missing, so each caller shows its own notice. Throws on real errors
   * (cancelled captures resolve, never throw).
   */
  async function createCaptureItem(
    batchId: string,
    itemType: "document" | "photo" | "interview",
    batchName?: string | null,
  ): Promise<{
    route: Route | null;
    noFix: boolean;
    /** S6 coarse fallback: worst approximate meters, or null when no shot is approximate. */
    approxAccuracyM: number | null;
    partialError: boolean;
  }> {
    // Capture first: a document or photo record is created only when the
    // camera returned at least one image, so a cancelled shot leaves no
    // empty item behind. The GPS setting travels on this first capture
    // too, and a missing fix shows the same notice as the item screens.
    // R6 S6: the ficha defaults to the capture date/place plus the
    // Ajustes defaults; the Rust store numbers the title. GPS off never
    // yields coordinates (the extractors return null then).
    const now = new Date();
    const capturedAt = now.toISOString();
    const appLang = getLang();
    const settings = await loadFichaDefaultsForm().catch(() => ({
      name: "",
      coverage: "",
      language: "",
      source: "",
      rights: "",
    }));
    let noFix = false;
    let approxAccuracyM: number | null = null;
    if (itemType === "document") {
      // I8 (c): the destination batch travels so the camera top bar
      // shows «va a {lote}».
      const first = await captureFirstDocument({ batchName: batchName ?? null });
      if (first.paths.length === 0)
        return { route: null, noFix: false, approxAccuracyM: null, partialError: false };
      noFix = first.noFix;
      approxAccuracyM = first.approxAccuracyM;
      // A document is dated by its first page's own shutter time.
      const docCapturedAt = documentCapturedAt(first.session, now);
      const defaults = buildNewItemDefaults({
        itemType,
        now: new Date(docCapturedAt),
        coords: first.coords,
        settings,
        appLang,
      });
      const item = await createItem(
        batchId,
        "document",
        docCapturedAt,
        JSON.stringify(defaults.metadata),
        undefined,
        defaults.provisional,
      );
      for (const path of first.paths) {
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
      return {
        route: { screen: "document", itemId: item.id },
        noFix,
        approxAccuracyM,
        partialError: false,
      };
    }
    if (itemType === "photo") {
      // R11 S11 burst: the camera stays open and «Listo» returns every
      // shot; on return ONE photo item is created per shot (numbered
      // titles, R6 defaults, per-shot GPS coords, auto-correct per item).
      // «Volver a sacar» (inside the item screens) stays single-shot.
      // I8 (c): the destination batch travels («va a {lote}»).
      const first = await captureFirstPhotos({ batchName: batchName ?? null });
      if (first.paths.length === 0)
        return { route: null, noFix: false, approxAccuracyM: null, partialError: false };
      const burst = await createPhotoBurstItems(batchId, first.session, first.gpsEnabled, {
        now: () => now,
        appLang,
        loadDefaultsForm: async () => settings,
        createItem: (bid, type, at, meta, _parts, provisional) =>
          createItem(bid, type, at, meta, undefined, provisional),
        registerFile: (itemId, role, path) => registerFile(itemId, role, path),
        enqueueAutoCorrect: (path, target) => {
          void enqueueAutoCorrect(path, target);
        },
        enqueueAutoOcr: (itemId, imagePath) => {
          void maybeEnqueueAutoOcr(itemId, imagePath, "photo");
        },
      });
      noFix = burst.noFix;
      approxAccuracyM = burst.approxAccuracyM;
      if (burst.itemIds.length === 0) {
        throw new Error("burst-empty");
      }
      return {
        route: burstReturnRoute(batchId, burst.itemIds),
        noFix,
        approxAccuracyM,
        partialError: burst.failed > 0,
      };
    }
    // Interviews trust the recording time and place (S6b, unmarked):
    // the fix is read now so the pre-recording ficha already shows it.
    const gpsEnabled = await loadGpsEnabled().catch(() => false);
    const coords = gpsEnabled ? await currentLocation() : null;
    const defaults = buildNewItemDefaults({
      itemType,
      now,
      coords,
      settings,
      appLang,
    });
    const item = await createItem(
      batchId,
      itemType,
      capturedAt,
      JSON.stringify(defaults.metadata),
      defaults.participants.length > 0 ? JSON.stringify(defaults.participants) : undefined,
      undefined,
    );
    return {
      route: { screen: "interview", itemId: item.id },
      noFix,
      approxAccuracyM,
      partialError: false,
    };
  }

  async function submitNewItem(
    batchId: string,
    itemType: "document" | "photo" | "interview",
  ): Promise<void> {
    if (itemBusy) return;
    itemBusy = true;
    batchError = null;
    captureNotice = null;
    captureDenied = false;
    try {
      // I8 (c): the open batch names the camera destination («va a
      // {lote}»); a mismatch falls back to the mode pill only.
      const created = await createCaptureItem(
        batchId,
        itemType,
        batchDetail?.id === batchId ? batchDetail.name : null,
      );
      if (created.noFix) captureNotice = s.gpsNoFixNotice;
      else if (created.approxAccuracyM !== null)
        captureNotice = formatApproxNotice(s.gpsApproxNotice, created.approxAccuracyM);
      if (created.partialError) batchError = s.burstPartialError;
      if (created.route) go(created.route);
    } catch (error) {
      if (isCancelled(error)) return;
      if (isCameraDeniedFailure(error)) {
        // I6 S12 denied screen instead of the banner; the batch list
        // below stays usable.
        captureDenied = true;
        batchError = null;
      } else {
        batchError = message(error);
      }
    } finally {
      itemBusy = false;
    }
  }

  /**
   * R10 S10: resolve the «Capturas rápidas» batch — the stored id when it
   * still exists, otherwise a fresh batch named in the current app
   * language. Identified by setting, never by name; a deleted batch is
   * simply created again.
   */
  async function ensureQuickBatch(): Promise<{ id: string; name: string }> {
    const stored = await getSetting(QUICK_BATCH_SETTING_KEY).catch(() => null);
    const rows = await listBatches();
    const kept = resolveQuickBatchId(stored, rows);
    // I8 (c): the name travels with the id so the camera top bar shows
    // «va a {lote}» even for a just-created quick batch.
    if (kept)
      return {
        id: kept,
        name: rows.find((batch) => batch.id === kept)?.name ?? quickBatchName(getLang()),
      };
    const batch = await createBatch(quickBatchName(getLang()));
    await setSetting(QUICK_BATCH_SETTING_KEY, batch.id);
    return { id: batch.id, name: batch.name };
  }

  /**
   * R10 S10 cover shortcuts: «Foto» captures like a photo item (burst,
   * GPS, R9, R6 defaults) into «Capturas rápidas» and opens the photo
   * (one shot) or the batch (several); «Grabar»
   * creates an interview there and opens it at the pre-recording step,
   * where the consent flow still runs before any recording.
   */
  async function submitQuickCapture(itemType: "photo" | "interview"): Promise<void> {
    if (quickBusy) return;
    quickBusy = true;
    quickError = null;
    quickNotice = null;
    try {
      const quick = await ensureQuickBatch();
      const created = await createCaptureItem(quick.id, itemType, quick.name);
      if (created.noFix) quickNotice = s.gpsNoFixNotice;
      else if (created.approxAccuracyM !== null)
        quickNotice = formatApproxNotice(s.gpsApproxNotice, created.approxAccuracyM);
      if (created.partialError) quickError = s.burstPartialError;
      if (created.route) go(created.route);
    } catch (error) {
      if (isCancelled(error)) return;
      quickError = message(error);
    } finally {
      quickBusy = false;
    }
  }

  function itemState(item: ItemSummary): string | null {
    return itemStateLabel(
      {
        itemType: item.itemType,
        consentStatus: item.consentStatus,
        pageCount: pageCounts[item.id] ?? 0,
      },
      langCur,
    );
  }

  onMount(() => {
    async function init(): Promise<void> {
      try {
        appVersion = await getVersion();
      } catch {
        appVersion = "dev";
      }
      try {
        langCur = await loadLanguage();
      } catch {
        langCur = getLang();
      }
      // T34 S7: one-time Documents default (fresh installs OFF, existing
      // installs keep ON). Awaited so the first capture can never read
      // the unset key; readers additionally treat unset as OFF.
      try {
        await ensureAutoCorrectDocumentsDefault();
      } catch {
        // The strict parse already defaults OFF; the next load retries.
      }
      // I1 S13: apply the stored theme (system/light/dark) and follow
      // the OS scheme while the preference is `system`.
      try {
        stopThemeWatch = await initTheme();
      } catch {
        // The dark defaults stand; the next startup retries.
      }
      // I2 S14: complete any deferred deletes left by an app kill.
      // Fire-and-forget: the pending marks apply when the store
      // answers and screens filter them reactively; a slow delete
      // never blocks the first paint. Screens pass their own delete
      // functions here so this module never touches store/Rust rules.
      // T37: the model executor honors the `deleted` flag like the
      // Models screen — a `{deleted:false}` backend answer rejects so
      // recovery counts it failed instead of silently completing.
      void recoverPendingDeletes({
        item: (id) => deleteItem(id),
        page: (id) => deletePage(id),
        model: async (id) => {
          const outcome = await deleteModel(id);
          if (!deletionSucceeded(outcome)) {
            throw new Error(`model delete reported deleted:false (${id})`);
          }
        },
      }).catch(() => {
        // Failed recoveries clear their marks record by record (see
        // `recoverPendingDeletes`), so the items reappear and stay
        // deletable by hand; the next startup retries what persists.
      });
      syncFromHash();
      // R9b one-time repair: drops edited files left by the bogus
      // trim-only auto edits and re-enqueues the fixed correction.
      // Fire and forget: it never blocks startup, and pre-R9b rows
      // without the auto mark are deliberately left alone (reported in
      // the log, indistinguishable from manual crops).
      void repairBogusAutoTrims().catch(() => {});
    }
    void init();
    const unsubscribeLang = subscribeLang(() => {
      langCur = getLang();
    });
    // S9d live refresh: a background correction that lands while the
    // batch detail is open re-lists it silently (no loading flicker, no
    // scroll loss). Document/photo routes refresh via their own screens,
    // which own the editor-defer decision; App only keeps the list fresh.
    const unsubscribeAutoCorrect = onAutoCorrectDone(() => {
      if (route.screen === "batch") void refreshBatchSilent(route.batchId);
    });
    // R13 S7: recognition completions (batch run, automatic queue)
    // reload the «Texto» chips without touching the list itself.
    const unsubscribeOcrQueue = sharedOcrQueue.subscribe(() => {
      if (route.screen === "batch") queueOcrReload(route.batchId);
    });
    // I4 S14: a deferred delete settling (expiry deleted it for good,
    // undo restored it) must refresh the open batch list: the filter
    // above hides the item while pending, and only a reload drops the
    // deleted row (or brings back the restored one). Rare events only.
    let lastPendingKey: string | null = null;
    const unsubscribePending = subscribePending((records) => {
      pendingList = records;
      const key = records.map((record) => `${record.kind}:${record.id}`).join(",");
      if (lastPendingKey === null) {
        lastPendingKey = key;
        return;
      }
      if (key === lastPendingKey) return;
      lastPendingKey = key;
      if (route.screen === "batch") void refreshBatchSilent(route.batchId);
    });
    window.addEventListener("hashchange", syncFromHash);
    return () => {
      window.removeEventListener("hashchange", syncFromHash);
      stopThemeWatch?.();
      stopThemeWatch = null;
      unsubscribeLang();
      unsubscribeAutoCorrect();
      unsubscribeOcrQueue();
      unsubscribePending();
    };
  });
</script>

<main>
  {#key langCur}
  {#if route.screen === "cover"}
    <!-- I3 S12 portada (07 `s-portada`): name on top, offline subtitle,
      large geometric mark, three capture buttons with sublabels, the
      offline banner with REAL totals, and the scan entry. No slogans. -->
    <section class="page cover" aria-label={s.appTitle}>
      <header class="cover-top">
        <span class="cover-sp" aria-hidden="true"></span>
        <a
          class="icon-btn"
          href={hashFor({ screen: "settings" })}
          aria-label={s.settings}
          onclick={() => (settingsReturn = { screen: "cover" })}
        >
          <Icon name="settings" />
        </a>
      </header>
      <h1 class="cover-title">{s.appTitle}</h1>
      <p class="cover-sub">{s.coverSub}</p>
      <div class="cover-logo" aria-hidden="true">
        <Logo size={116} />
      </div>
      {#if quickError || quickNotice}
        <div class="cover-banners">
          {#if quickError}
            <div class="banner banner-danger" role="alert">
              <Icon name="warning" size={18} /><span>{quickError}</span>
            </div>
          {/if}
          {#if quickNotice}
            <div class="banner banner-warning" role="status">
              <Icon name="warning" size={18} /><span>{quickNotice}</span>
            </div>
          {/if}
        </div>
      {/if}
      <nav class="cover-row" aria-label={s.coverShortcuts}>
        <button
          type="button"
          class="cover-shortcut"
          onclick={() => void submitQuickCapture("photo")}
          disabled={quickBusy}
        >
          <Icon name="photo" size={26} /><span>{s.newPhoto}</span>
          <small>{s.coverFotoSub}</small>
        </button>
        <button
          type="button"
          class="cover-shortcut"
          onclick={() => void submitQuickCapture("interview")}
          disabled={quickBusy}
        >
          <Icon name="record" size={26} /><span>{s.recordInterview}</span>
          <small>{s.coverRecordSub}</small>
        </button>
        <a class="cover-shortcut" href={hashFor({ screen: "batches" })}>
          <Icon name="document" size={26} /><span>{s.batches}</span>
          <small>
            {#if batchesLoading}
              …
            {:else}
              {formatBatchCount(batches.length, langCur)} · {formatItemCount(
                Math.max(
                  0,
                  batches.reduce((total, batch) => total + batch.itemCount, 0) - pendingItemCount,
                ),
                langCur,
              )}
            {/if}
          </small>
        </a>
      </nav>
      {#if !batchesLoading && !batchesError}
        {@const coverItems = Math.max(
          0,
          batches.reduce((total, batch) => total + batch.itemCount, 0) - pendingItemCount,
        )}
        {@const coverSpace = batches.reduce(
          (total, batch) => total + batch.spaceBytes,
          0,
        )}
        <div class="cover-off">
          <Icon name="check" size={18} />
          <span>
            {s.coverOffline
              .replace("{items}", formatItemCount(coverItems, langCur))
              .replace("{space}", formatSpace(coverSpace))}
          </span>
        </div>
      {/if}
      <p class="eyebrow">{s.coverScanEyebrow}</p>
      <a
        class="btn btn-secondary block"
        href={hashFor({ screen: "batches" })}
      >
        {s.coverScanAction}
      </a>
    </section>
  {:else if route.screen === "batches"}
    <section class="page" aria-label={s.batches}>
      <!-- I3 S12 Lotes (07 `s-lotes`): back, title + version/counts, gear. -->
      <TopBar
        backHref={hashFor({ screen: "cover" })}
        backLabel={s.backToCover}
        title={s.appTitle}
        subtitle={batchesLoading
          ? `${s.versionLabel} ${appVersion}`
          : `${s.versionLabel} ${appVersion} · ${formatBatchCount(batches.length, langCur)}`}
      >
        {#snippet actions()}
          <a
            class="icon-btn"
            href={hashFor({ screen: "settings" })}
            aria-label={s.settings}
            onclick={() => (settingsReturn = { screen: "batches" })}
          >
            <Icon name="settings" />
          </a>
        {/snippet}
      </TopBar>
      {#if batchesLoading}
        <p class="loading" role="status">{s.loading}</p>
      {:else if batchesError}
        <div class="banner banner-danger" role="alert">
          <Icon name="warning" size={18} /><span>{s.loadError}</span>
        </div>
        <button class="btn btn-ghost" onclick={() => void loadBatches()}>{s.retry}</button>
      {:else}
        {#if batches.length === 0}
          <p class="empty">{s.noBatches}</p>
          <p class="hint">{s.noBatchesHelp}</p>
          <div class="thumb-zone">
            <button
              type="button"
              class="btn btn-primary"
              onclick={() => batchNameInput?.focus()}
            >
              <Icon name="plus" /> {s.createFirstBatch}
            </button>
          </div>
        {:else}
          <ul class="list">
            {#each batches as batch (batch.id)}
              <li>
                <div class="batch-row">
                  <a
                    class="row batch-main"
                    href={hashFor({ screen: "batch", batchId: batch.id })}
                  >
                    <span class="thumb" aria-hidden="true">
                      {batchInitials(batch.name)}
                    </span>
                    <span class="row-text">
                      <strong>{batch.name}</strong>
                      <small>
                        {formatItemCount(
                          visibleCountForBatch(batch.itemCount, pendingList, batch.id),
                          langCur,
                        )} · {formatSpace(
                          batch.spaceBytes,
                        )} · {formatBatchDate(batch.createdAt, langCur)}
                      </small>
                    </span>
                    <span class="chev" aria-hidden="true"><Icon name="back" /></span>
                  </a>
                  <button
                    type="button"
                    class="icon-btn"
                    aria-label={s.moreOptions}
                    aria-haspopup="dialog"
                    onclick={() => openMenu(batch)}
                    disabled={rowBusy}
                  >
                    <Icon name="dots" />
                  </button>
                </div>
              </li>
            {/each}
          </ul>
        {/if}
        <form
          class="field"
          onsubmit={(event) => {
            event.preventDefault();
            void submitCreate();
          }}
        >
          <label class="field-label" for="new-batch-name">{s.batchNamePrompt}</label>
          <input
            id="new-batch-name"
            type="text"
            bind:value={newName}
            bind:this={batchNameInput}
            placeholder={s.batchNamePlaceholder}
            maxlength={BATCH_NAME_MAX}
            disabled={creating}
          />
          <p class="hint" role="status">{formatNameCounter(newNameCount, langCur)}</p>
          {#if createError}
            <p class="form-error" role="alert">{createError}</p>
          {/if}
          <div class="thumb-zone">
            <button type="submit" class="btn btn-primary" disabled={creating}>
              <Icon name="plus" /> {s.newBatch}
            </button>
          </div>
        </form>
      {/if}
    </section>
  {:else if route.screen === "batch" || route.screen === "export"}
    <!-- I3 S12 Lote (07 `s-lote`): flex column — TopBar, scrolling body,
      fixed bottom capture bar. The footer lives in normal flow, so the
      list never slides behind it and the safe-area inset is inside. -->
    <section class="page page-batch" aria-label={s.batch}>
      {#if batchLoading}
        <p class="loading" role="status">{s.loading}</p>
      {:else if batchError || !batchDetail}
        <TopBar
          backHref={hashFor({ screen: "batches" })}
          backLabel={s.backToBatches}
          title={s.batch}
        />
        <div class="banner banner-danger" role="alert">
          <Icon name="warning" size={18} /><span>{batchError ?? s.loadError}</span>
        </div>
        <button
          class="btn btn-ghost"
          onclick={() => {
            if (route.screen === "batch" || route.screen === "export") void loadBatch(route.batchId);
          }}
        >
          {s.retry}
        </button>
      {:else if batchDetail}
        {@const detail = batchDetail}
        <TopBar
          backHref={hashFor({ screen: "batches" })}
          backLabel={s.backToBatches}
          title={detail.name}
          subtitle="{formatItemCount(visibleItems.length, langCur)} · {s.spaceUsed}: {formatSpace(
            detail.spaceBytes,
          )}"
        >
          {#snippet actions()}
            <button
              type="button"
              class="icon-btn"
              aria-label={s.moreOptions}
              aria-haspopup="dialog"
              onclick={() => openMenu(detail)}
            >
              <Icon name="dots" />
            </button>
          {/snippet}
        </TopBar>
        <div class="batch-body">
          {#if bulkNotice && route.screen === "batch"}
            <div class="banner banner-info" role="status">
              <Icon name="info" size={18} />
              <span>
                {formatBulkDeletedNotice(bulkNotice.count, bulkNotice.packageCreatedAt, langCur)}
              </span>
            </div>
            <button class="btn btn-ghost" onclick={() => void dismissBulkNotice(detail.id)}>
              {s.dismiss}
            </button>
          {/if}
          {#if route.screen === "export"}
            <ExportScreen batchId={detail.id} />
          {:else}
            {#if captureDenied}
              <PermissionScreen
                kind="camera"
                backLabel={s.permBackBatch}
                onBack={() => (captureDenied = false)}
              />
            {/if}
            {#if batchError}
              <div class="banner banner-danger" role="alert">
                <Icon name="warning" size={18} /><span>{batchError}</span>
              </div>
            {/if}
            {#if captureNotice}
              <div class="banner banner-warning" role="status">
                <Icon name="warning" size={18} /><span>{captureNotice}</span>
              </div>
            {/if}
            <BatchOcr
              batchId={detail.id}
              onManageModels={() => {
                settingsReturn = { screen: "batch", batchId: detail.id };
                go({ screen: "settings" });
              }}
            />
            <h2 class="eyebrow">{s.recentItems}</h2>
            {#if visibleItems.length === 0}
              <p class="empty">{s.noItems}</p>
            {:else}
              <ul class="list">
                {#each visibleItems as item (item.id)}
                  {@const state = itemState(item)}
                  {@const itemReviewed = reviewed[item.id]}
                  <li>
                    <a class="row" href={hashFor(itemRoute(item.itemType, item.id))}>
                      <span class="thumb" aria-hidden="true">
                        {#if batchThumbs[item.id]}
                          <img src={batchThumbs[item.id]} alt="" loading="lazy" />
                        {:else}
                          <Icon name={iconFor(item.itemType)} size={24} />
                        {/if}
                        {#if item.itemType === "document" && (pageCounts[item.id] ?? 0) > 1}
                          <span class="thumb-badge">{pageCounts[item.id]}</span>
                        {/if}
                      </span>
                      <span class="row-text">
                        <strong>
                          {resolveItemTitle(item.itemType, item.title, langCur)}
                        </strong>
                        <small>
                          {itemTypeLabel(item.itemType, langCur)} ·
                          {formatItemDate(item.capturedAt)}
                        </small>
                        <span class="chiprow">
                          {#if state}
                            <Chip
                              variant={item.consentStatus === "granted" ? "ok" : "neutral"}
                              icon={item.consentStatus === "granted" ? "check" : undefined}
                              text={state}
                            />
                          {/if}
                          {#if ocrLookup.itemHasText(item.id, batchPageIds[item.id] ?? [])}
                            <span role="status" aria-label={s.ocrTextBadgeLabel}>
                              <Chip variant="ok" icon="txt" text={s.ocrTextBadge} />
                            </span>
                          {/if}
                          {#if itemReviewed === true}
                            <Chip variant="ok" icon="check" text={s.reviewed} />
                          {:else if itemReviewed === false}
                            <Chip variant="warn" icon="info" text={s.unreviewed} />
                          {/if}
                        </span>
                      </span>
                    </a>
                  </li>
                {/each}
              </ul>
            {/if}
          {/if}
        </div>
        {#if route.screen === "batch"}
          <BottomCaptureBar
            docLabel={s.newDocument}
            docSub={s.captureDocSub}
            photoLabel={s.newPhoto}
            photoSub={s.capturePhotoSub}
            interviewLabel={s.newInterview}
            interviewSub={s.captureInterviewSub}
            exportLabel={s.exportBatch}
            disabled={itemBusy}
            onDocument={() => void submitNewItem(detail.id, "document")}
            onPhoto={() => void submitNewItem(detail.id, "photo")}
            onInterview={() => void submitNewItem(detail.id, "interview")}
            onExport={() => go({ screen: "export", batchId: detail.id })}
          />
        {/if}
      {/if}
    </section>
  {:else if route.screen === "document" || route.screen === "photo" || route.screen === "interview"}
    <section
      class="page"
      aria-label={route.screen === "document"
        ? s.newDocument
        : route.screen === "photo"
          ? s.newPhoto
          : s.newInterview}
    >
      {#if openItem}
        <TopBar
          backHref={hashFor({ screen: "batch", batchId: openItem.batchId })}
          backLabel={s.backToBatches}
          title={resolveItemTitle(
            openItem.itemType,
            typeof openItem.metadata === "object" &&
              openItem.metadata !== null &&
              "title" in openItem.metadata
              ? String((openItem.metadata as { title: unknown }).title ?? "")
              : "",
            langCur,
          )}
          subtitle={itemTypeLabel(openItem.itemType, langCur)}
        />
        {#if route.screen === "document"}
          <DocumentScreen
            item={openItem}
            refresh={() => (openItem ? refreshOpenItemSilent(openItem.id) : Promise.resolve())}
            goBatch={() => go({ screen: "batch", batchId: openItem?.batchId ?? "" })}
          />
        {:else if route.screen === "photo"}
          <PhotoScreen
            item={openItem}
            refresh={() => (openItem ? refreshOpenItemSilent(openItem.id) : Promise.resolve())}
            goBatch={() => go({ screen: "batch", batchId: openItem?.batchId ?? "" })}
          />
        {:else}
          <InterviewScreen
            item={openItem}
            refresh={() => (openItem ? refreshOpenItemSilent(openItem.id) : Promise.resolve())}
            goBatch={() => go({ screen: "batch", batchId: openItem?.batchId ?? "" })}
          />
        {/if}
      {:else if openItemLoading}
        <p class="loading" role="status">{s.loading}</p>
      {:else}
        <div class="banner banner-danger" role="alert">
          <Icon name="warning" size={18} /><span>{s.loadError}</span>
        </div>
        <p><a href={hashFor({ screen: "batches" })}>{s.backToBatches}</a></p>
      {/if}
    </section>
  {:else if route.screen === "settings"}
    <section class="page" aria-label={s.settings}>
      <TopBar
        backHref={hashFor(settingsReturn)}
        backLabel={settingsReturn.screen === "cover" ? s.backToCover : s.backToBatches}
        title={s.settings}
      />
      <SettingsScreen />
    </section>
  {/if}
  {/key}
  <!-- I3 S12 lote menu (07 `ov-lote-menu`): renombrar con input,
    borrar solo en lote vacío (con el motivo si no), y confirmación en
    dos toques para el borrado real (S14). La abren las filas de Lotes
    y el ⋯ del detalle. -->
  <BottomSheet
    open={openMenuId !== null}
    label={menuBatch?.name ?? s.moreOptions}
    onClose={closeMenu}
  >
    {#if menuBatch}
      {@const sheetBatch = menuBatch}
      <h3 class="sheet-title">{sheetBatch.name}</h3>
      {#if editingId === sheetBatch.id}
        <form
          class="field"
          onsubmit={(event) => {
            event.preventDefault();
            void submitRename(sheetBatch.id);
          }}
        >
          <label class="field-label" for="sheet-rename-name">{s.rename}</label>
          <input
            id="sheet-rename-name"
            type="text"
            bind:value={editName}
            bind:this={renameInput}
            maxlength={BATCH_NAME_MAX}
            disabled={rowBusy}
            aria-label={s.batchNamePrompt}
          />
          <p class="hint" role="status">
            {formatNameCounter(Array.from(editName).length, langCur)}
          </p>
          <div class="row-actions">
            <button type="submit" class="btn btn-secondary" disabled={rowBusy}>
              {s.save}
            </button>
            <button
              type="button"
              class="btn btn-ghost"
              disabled={rowBusy}
              onclick={closeMenu}
            >
              {s.cancel}
            </button>
          </div>
        </form>
        {#if editError}
          <p class="form-error" role="alert">{editError}</p>
        {/if}
      {:else}
        <div class="sheet-actions">
          <button
            type="button"
            class="btn btn-secondary block"
            onclick={() => beginRename(sheetBatch)}
            disabled={rowBusy}
          >
            {s.rename}
          </button>
          {#if visibleCountForBatch(sheetBatch.itemCount, pendingList, sheetBatch.id) > 0}
            <div class="banner banner-warning" role="note">
              <Icon name="info" size={18} />
              <span>{s.deleteBatchDisabled}</span>
            </div>
            <button
              type="button"
              class="btn btn-danger block"
              disabled={true}
              title={s.deleteBatchDisabled}
            >
              {s.delete}
            </button>
          {:else}
            <button
              type="button"
              class="btn btn-danger block"
              class:armed={sheetArmed}
              disabled={rowBusy}
              onclick={() => {
                if (sheetArmed) void submitDelete(sheetBatch.id);
                else sheetArmed = true;
              }}
            >
              {sheetArmed ? s.deleteItemArmed : s.delete}
            </button>
          {/if}
          {#if editError}
            <p class="form-error" role="alert">{editError}</p>
          {/if}
          <button
            type="button"
            class="btn btn-ghost block"
            onclick={closeMenu}
          >
            {s.cancel}
          </button>
        </div>
      {/if}
    {/if}
  </BottomSheet>
  <Snackbar />
</main>
