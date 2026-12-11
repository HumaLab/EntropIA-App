<script lang="ts">
  import { onMount } from "svelte";
  import { getVersion } from "@tauri-apps/api/app";
  import { convertFileSrc } from "@tauri-apps/api/core";
  import { hashFor, itemRoute, parseHash, selectBatchSummary, type Route } from "./lib/router";
  import { formatSpace, validateBatchName } from "./lib/batches";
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
  import { getLang, stringsFor, subscribeLang, type Lang } from "./lib/i18n";
  import { friendlyBackendError } from "./lib/errors";
  import {
    ensureAutoCorrectDocumentsDefault,
    loadFichaDefaultsForm,
    loadGpsEnabled,
    loadLanguage,
  } from "./lib/settings";
  import { buildNewItemDefaults } from "./lib/defaults";
  import { currentLocation, openAppSettings, thumbnailPhoto } from "./lib/capture";
  import { formatApproxNotice } from "./lib/gps";
  import {
    bulkNoticeKey,
    formatBulkDeletedNotice,
    parseBulkNotice,
  } from "./lib/export";
  import { captureFirstDocument, captureFirstPhotos, documentCapturedAt, isCameraDeniedFailure } from "./lib/first-capture";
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
  let createError = $state<string | null>(null);
  let creating = $state(false);
  let editingId = $state<string | null>(null);
  let editName = $state("");
  let editError = $state<string | null>(null);
  let rowBusy = $state(false);
  // Lotes overflow: at most one row reveals its rename/delete actions.
  let openMenuId = $state<string | null>(null);

  // R10 S10 cover: quick-capture shortcuts into «Capturas rápidas».
  let quickBusy = $state(false);
  let quickError = $state<string | null>(null);
  let quickNotice = $state<string | null>(null);
  // Settings remember where they were opened from (cover or batches)
  // so their back button returns there.
  let settingsReturn = $state<Route>({ screen: "cover" });
  let settingsModelsOpen = $state(false);
  let batchSearch = $state("");
  const filteredBatches = $derived.by(() => {
    const q = batchSearch.trim().toLowerCase();
    if (!q) return batches;
    return batches.filter((b) => b.name.toLowerCase().includes(q));
  });

  // Lote screen.
  let batchDetail = $state<BatchSummary | null>(null);
  let items = $state<ItemSummary[]>([]);
  let pageCounts = $state<Record<string, number>>({});
  let batchLoading = $state(false);
  let batchError = $state<string | null>(null);
  let itemBusy = $state(false);
  let captureNotice = $state<string | null>(null);
  // F1 (settings button): opening the system settings page from the
  // camera-denied banner; a rejection shows a short friendly error
  // under the buttons instead of failing silently.
  let settingsOpening = $state(false);
  let settingsOpenError = $state<string | null>(null);
  /** True when the batch error is a camera-denied one (either language). */
  const cameraDenied = $derived(batchError !== null && isCameraDeniedFailure(batchError));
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

  // Status dots cycle the artboard accents (accent / ok / warning).
  const dots = ["var(--accent)", "var(--success)", "var(--warning)"];

  function iconFor(itemType: string): IconName {
    if (itemType === "document") return "document";
    if (itemType === "photo") return "photo";
    if (itemType === "interview") return "interview";
    return "info";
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
    settingsOpenError = null;
    batchDetail = null;
    items = [];
    pageCounts = {};
    bulkNotice = null;
    batchThumbs = {};
    batchThumbFailed = {};
    ocrTargets = [];
    batchPageIds = {};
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
    route = parseHash(window.location.hash);
    loadRoute(route);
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

  function beginRename(batch: BatchSummary): void {
    editingId = batch.id;
    editName = batch.name;
    editError = null;
  }

  /** Overflow toggle: one open menu at a time; leaving a row drops
      its rename draft so a hidden form never keeps stale state. */
  function toggleMenu(id: string): void {
    if (openMenuId === id) {
      openMenuId = null;
      editingId = null;
      editError = null;
    } else {
      openMenuId = id;
      if (editingId !== null && editingId !== id) {
        editingId = null;
        editError = null;
      }
    }
  }

  async function submitRename(id: string): Promise<void> {
    const invalid = validationMessage(editName);
    editError = invalid;
    if (invalid || rowBusy) return;
    rowBusy = true;
    try {
      await renameBatch(id, editName.trim());
      editingId = null;
      editName = "";
      openMenuId = null;
      await loadBatches();
    } catch (error) {
      editError = message(error);
    } finally {
      rowBusy = false;
    }
  }

  async function submitDelete(id: string): Promise<void> {
    if (rowBusy) return;
    rowBusy = true;
    try {
      await deleteBatch(id);
      openMenuId = null;
      await loadBatches();
    } catch (error) {
      // Surface the failure on the row being deleted (keep its menu
      // open so the message stays visible).
      editingId = id;
      openMenuId = id;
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
      const first = await captureFirstDocument();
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
      const first = await captureFirstPhotos();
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
    settingsOpenError = null;
    try {
      const created = await createCaptureItem(batchId, itemType);
      if (created.noFix) captureNotice = s.gpsNoFixNotice;
      else if (created.approxAccuracyM !== null)
        captureNotice = formatApproxNotice(s.gpsApproxNotice, created.approxAccuracyM);
      if (created.partialError) batchError = s.burstPartialError;
      if (created.route) go(created.route);
    } catch (error) {
      if (isCancelled(error)) return;
      batchError = message(error);
    } finally {
      itemBusy = false;
    }
  }

  /**
   * F1 (settings button): opens the app's page in the system
   * settings from the camera-denied banner. A rejection (older
   * native, no handler) shows a short friendly error under the
   * buttons; the retry stays available.
   */
  async function openSystemSettings(): Promise<void> {
    if (settingsOpening) return;
    settingsOpening = true;
    settingsOpenError = null;
    try {
      await openAppSettings();
    } catch (failure) {
      settingsOpenError = message(failure);
    } finally {
      settingsOpening = false;
    }
  }

  /**
   * R10 S10: resolve the «Capturas rápidas» batch — the stored id when it
   * still exists, otherwise a fresh batch named in the current app
   * language. Identified by setting, never by name; a deleted batch is
   * simply created again.
   */
  async function ensureQuickBatch(): Promise<string> {
    const stored = await getSetting(QUICK_BATCH_SETTING_KEY).catch(() => null);
    const rows = await listBatches();
    const kept = resolveQuickBatchId(stored, rows);
    if (kept) return kept;
    const batch = await createBatch(quickBatchName(getLang()));
    await setSetting(QUICK_BATCH_SETTING_KEY, batch.id);
    return batch.id;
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
      const batchId = await ensureQuickBatch();
      const created = await createCaptureItem(batchId, itemType);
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
    window.addEventListener("hashchange", syncFromHash);
    return () => {
      window.removeEventListener("hashchange", syncFromHash);
      unsubscribeLang();
      unsubscribeAutoCorrect();
      unsubscribeOcrQueue();
    };
  });
</script>

<main>
  {#key langCur}
  {#if route.screen === "cover"}
    <!-- R10 S10 portada: name on top, large geometric logo centered in
      the remaining space, small icon shortcuts at the bottom plus the
      batch list entry. No slogans: an academic app with plain labels. -->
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
      <h1 class="cover-title" aria-label={s.appTitle}>
        <span class="brand-accent">E</span>ntrop<span class="brand-accent">IA</span>
      </h1>
      <div class="cover-logo" aria-hidden="true">
        <Logo size={180} />
      </div>
      {#if appVersion}
        <p class="cover-version">HLab · {s.versionLabel} {appVersion}</p>
      {/if}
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
      {#if batches.length > 0}
        {@const latest = batches[0]}
        <a class="cover-resume" href={hashFor({ screen: "batch", batchId: latest.id })}>
          <Icon name="document" size={20} />
          <span class="cover-resume-text">
            <small>{langCur === "es" ? "Continuar último" : "Continue latest"}</small>
            <strong>{latest.name}</strong>
          </span>
          <span class="meta">{latest.itemCount} {s.itemsCount}</span>
        </a>
      {/if}
      <nav class="cover-row" aria-label={s.coverShortcuts}>
        <button
          type="button"
          class="cover-shortcut"
          onclick={() => void submitQuickCapture("photo")}
          disabled={quickBusy}
        >
          <Icon name="photo" size={26} /><span>{s.newPhoto}</span>
        </button>
        <button
          type="button"
          class="cover-shortcut"
          onclick={() => void submitQuickCapture("interview")}
          disabled={quickBusy}
        >
          <Icon name="record" size={26} /><span>{s.recordInterview}</span>
        </button>
        <a class="cover-shortcut" href={hashFor({ screen: "batches" })}>
          <Icon name="document" size={26} /><span>{s.batches}</span>
        </a>
      </nav>
    </section>
  {:else if route.screen === "batches"}
    <section class="page" aria-label={s.batches}>
      <header class="brandbar">
        <a class="icon-btn" href={hashFor({ screen: "cover" })} aria-label={s.backToCover}>
          <Icon name="back" />
        </a>
        <span class="brand">
          <span class="brand-mark" aria-hidden="true"><Logo size={22} /></span>
          <span class="brand-text">
            <strong aria-label={s.appTitle}><span class="brand-accent">E</span>ntrop<span class="brand-accent">IA</span></strong>
          </span>
        </span>
        <a
          class="icon-btn"
          href={hashFor({ screen: "settings" })}
          aria-label={s.settings}
          onclick={() => (settingsReturn = { screen: "batches" })}
        >
          <Icon name="settings" />
        </a>
      </header>
      <p class="version">{s.versionLabel} {appVersion}</p>
      <h2 class="eyebrow">{s.batches}</h2>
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
        {:else}
          <div class="field">
            <input
              type="search"
              bind:value={batchSearch}
              placeholder={langCur === "es" ? "Buscar lote…" : "Search batch…"}
              aria-label={langCur === "es" ? "Buscar lote" : "Search batch"}
            />
          </div>
          {#if filteredBatches.length === 0}
            <p class="empty">{langCur === "es" ? "Sin lotes que coincidan." : "No matching batches."}</p>
          {:else}
          <ul class="list">
            {#each filteredBatches as batch, i (batch.id)}
              <li>
                <div class="batch-row">
                  <a
                    class="row batch-main"
                    href={hashFor({ screen: "batch", batchId: batch.id })}
                  >
                    <span
                      class="b-dot"
                      style:background={dots[i % dots.length]}
                      aria-hidden="true"
                    ></span>
                    <span class="row-text">
                      <strong>{batch.name}</strong>
                      <small>
                        {batch.itemCount} {s.itemsCount} · {s.spaceUsed}:
                        {formatSpace(batch.spaceBytes)} · {formatItemDate(batch.createdAt)}
                      </small>
                    </span>
                    <span class="chev" aria-hidden="true"><Icon name="back" /></span>
                  </a>
                  <button
                    type="button"
                    class="icon-btn"
                    aria-label={s.moreOptions}
                    aria-expanded={openMenuId === batch.id}
                    aria-controls={`batch-menu-${batch.id}`}
                    onclick={() => toggleMenu(batch.id)}
                    disabled={rowBusy}
                  >
                    <Icon name="dots" />
                  </button>
                </div>
                {#if openMenuId === batch.id}
                  <div class="batch-menu" id={`batch-menu-${batch.id}`}>
                    {#if editingId === batch.id}
                      <form
                        class="field"
                        onsubmit={(event) => {
                          event.preventDefault();
                          void submitRename(batch.id);
                        }}
                      >
                        <input
                          type="text"
                          bind:value={editName}
                          maxlength={100}
                          disabled={rowBusy}
                          aria-label={s.batchNamePrompt}
                        />
                        <div class="row-actions">
                          <button type="submit" class="btn btn-secondary" disabled={rowBusy}>
                            {s.save}
                          </button>
                          <button
                            type="button"
                            class="btn btn-ghost"
                            disabled={rowBusy}
                            onclick={() => {
                              editingId = null;
                              editError = null;
                            }}
                          >
                            {s.cancel}
                          </button>
                        </div>
                      </form>
                      {#if editError}
                        <p class="form-error" role="alert">{editError}</p>
                      {/if}
                    {:else}
                      <div class="row-actions">
                        <button
                          type="button"
                          class="btn btn-ghost"
                          onclick={() => beginRename(batch)}
                          disabled={rowBusy}
                        >
                          {s.rename}
                        </button>
                        <button
                          type="button"
                          class="btn btn-ghost"
                          onclick={() => void submitDelete(batch.id)}
                          disabled={rowBusy || batch.itemCount > 0}
                          title={batch.itemCount > 0 ? s.deleteBatchDisabled : undefined}
                        >
                          {s.delete}
                        </button>
                        {#if batch.itemCount > 0}
                          <span class="hint">{s.deleteBatchDisabled}</span>
                        {/if}
                      </div>
                    {/if}
                  </div>
                {/if}
              </li>
            {/each}
          </ul>
          {/if}
        {/if}
        <form
          class="field new-batch-form"
          onsubmit={(event) => {
            event.preventDefault();
            void submitCreate();
          }}
        >
          <div class="new-batch-bar">
            <input
              id="new-batch-name"
              type="text"
              bind:value={newName}
              placeholder={s.batchNamePrompt}
              aria-label={s.batchNamePrompt}
              maxlength={100}
              disabled={creating}
            />
            <button type="submit" class="btn btn-primary new-batch-btn" disabled={creating}>
              <Icon name="plus" size={16} />{s.newBatch}
            </button>
          </div>
          {#if createError}
            <p class="form-error" role="alert">{createError}</p>
          {/if}
        </form>
      {/if}
    </section>
  {:else if route.screen === "batch" || route.screen === "export"}
    <section class="page" aria-label={s.batch}>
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
        {#if cameraDenied}
          <!-- F1 (settings button): a capture failure hides the detail
            (`batchError || !batchDetail` above), so the row lives here
            next to Reintentar — not in the detail branch below, which is
            unreachable while batchError is set. -->
          <div class="row-actions">
            <button
              type="button"
              class="btn btn-ghost"
              onclick={() => {
                if (route.screen === "batch" || route.screen === "export") void loadBatch(route.batchId);
              }}
              disabled={itemBusy}
            >
              {s.retry}
            </button>
            <button
              type="button"
              class="btn btn-secondary"
              onclick={() => void openSystemSettings()}
              disabled={settingsOpening || itemBusy}
            >
              {s.openSystemSettings}
            </button>
          </div>
          {#if settingsOpenError}
            <p class="form-error" role="alert">{settingsOpenError}</p>
          {/if}
        {:else}
          <button
            class="btn btn-ghost"
            onclick={() => {
              if (route.screen === "batch" || route.screen === "export") void loadBatch(route.batchId);
            }}
          >
            {s.retry}
          </button>
        {/if}
      {:else if batchDetail}
        {@const detail = batchDetail}
        <TopBar
          backHref={hashFor({ screen: "batches" })}
          backLabel={s.backToBatches}
          title={detail.name}
          subtitle="{detail.itemCount} {s.itemsCount} · {s.spaceUsed}: {formatSpace(
            detail.spaceBytes,
          )}"
        >
          {#snippet actions()}
            {#if route.screen === "batch"}
              <button
                type="button"
                class="btn btn-ghost"
                onclick={() => go({ screen: "export", batchId: detail.id })}
              >
                <Icon name="export" size={18} /> {s.exportTitle}
              </button>
            {/if}
          {/snippet}
        </TopBar>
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
          <BatchOcr batchId={detail.id} />
          <h2 class="eyebrow">{s.recentItems}</h2>
          {#if items.length === 0}
            <p class="empty">{s.noItems}</p>
          {:else}
            <ul class="list">
              {#each items as item (item.id)}
                {@const state = itemState(item)}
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
                      {#if state}
                        <span class="chip" class:ok={item.consentStatus === "granted"}>
                          {#if item.consentStatus === "granted"}
                            <Icon name="check" size={12} />
                          {/if}
                          {state}
                        </span>
                      {/if}
                      {#if ocrLookup.itemHasText(item.id, batchPageIds[item.id] ?? [])}
                        <span class="chip" role="status" aria-label={s.ocrTextBadgeLabel}>
                          {s.ocrTextBadge}
                        </span>
                      {/if}
                    </span>
                  </a>
                </li>
              {/each}
            </ul>
          {/if}
          <div class="capture-dock-wrap">
            <h2 class="eyebrow">{s.captureSection}</h2>
            <div class="capture-dock" role="group" aria-label={s.captureSection}>
              <button
                type="button"
                class="cap cap-dock-primary"
                onclick={() => void submitNewItem(detail.id, "document")}
                disabled={itemBusy}
              >
                <Icon name="document" size={20} /><span class="cap-title">{s.newDocument}</span><small>{s.captureDocSub}</small>
              </button>
              <button
                type="button"
                class="cap"
                onclick={() => void submitNewItem(detail.id, "photo")}
                disabled={itemBusy}
              >
                <Icon name="photo" size={20} /><span class="cap-title">{s.newPhoto}</span><small>{s.capturePhotoSub}</small>
              </button>
              <button
                type="button"
                class="cap"
                onclick={() => void submitNewItem(detail.id, "interview")}
                disabled={itemBusy}
              >
                <Icon name="interview" size={20} /><span class="cap-title">{s.newInterview}</span><small>{s.captureInterviewSub}</small>
              </button>
            </div>
          </div>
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
    <section class="page" aria-label={settingsModelsOpen ? s.modelsTitle : s.settings}>
      {#if settingsModelsOpen}
        <TopBar
          onBack={() => (settingsModelsOpen = false)}
          backLabel={s.settings}
          title={s.modelsTitle}
        />
      {:else}
        <TopBar
          backHref={hashFor(settingsReturn)}
          backLabel={settingsReturn.screen === "cover" ? s.backToCover : s.backToBatches}
          title={s.settings}
        />
      {/if}
      <SettingsScreen bind:modelsOpen={settingsModelsOpen} />
    </section>
  {/if}
  {/key}
</main>
