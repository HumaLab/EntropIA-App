<script lang="ts">
  import { onMount } from "svelte";
  import { getVersion } from "@tauri-apps/api/app";
  import { hashFor, parseHash, type Route } from "./lib/router";
  import { formatSpace, validateBatchName } from "./lib/batches";
  import {
    formatItemDate,
    itemStateLabel,
    itemTypeIcon,
    itemTypeLabel,
    resolveItemTitle,
  } from "./lib/items";
  import DocumentScreen from "./lib/DocumentScreen.svelte";
  import InterviewScreen from "./lib/InterviewScreen.svelte";
  import PhotoScreen from "./lib/PhotoScreen.svelte";
  import ExportScreen from "./lib/ExportScreen.svelte";
  import SettingsScreen from "./lib/SettingsScreen.svelte";
  import { getLang, stringsFor, subscribeLang, type Lang } from "./lib/i18n";
  import { friendlyBackendError } from "./lib/errors";
  import { loadLanguage } from "./lib/settings";
  import {
    bulkNoticeKey,
    formatBulkDeletedNotice,
    parseBulkNotice,
  } from "./lib/export";
  import { captureFirstDocument, captureFirstPhoto } from "./lib/first-capture";
  import { isCancelled } from "./lib/items";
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
    renameBatch,
    setSetting,
    type BatchSummary,
    type ItemDetail,
    type ItemSummary,
  } from "./lib/store";

  // Reactive language: `s` follows the runtime switch, and the keyed
  // content below remounts screens (they read `currentStrings()` once).
  let langCur = $state<Lang>(getLang());
  const s = $derived(stringsFor(langCur));

  function message(error: unknown): string {
    return friendlyBackendError(error, langCur);
  }

  // Displayed under the title. Falls back to a placeholder until the
  // Tauri bridge answers (e.g. plain `vite dev` without the shell).
  let appVersion = $state("…");
  let route = $state<Route>({ screen: "batches" });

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

  // Lote screen.
  let batchDetail = $state<BatchSummary | null>(null);
  let items = $state<ItemSummary[]>([]);
  let pageCounts = $state<Record<string, number>>({});
  let batchLoading = $state(false);
  let batchError = $state<string | null>(null);
  let itemBusy = $state(false);
  let captureNotice = $state<string | null>(null);
  let bulkNotice = $state<{ count: number; packageCreatedAt: string } | null>(null);

  // Item placeholder screens.
  let openItem = $state<ItemDetail | null>(null);
  let openItemLoading = $state(false);

  // Monotonic token so a slow load cannot overwrite a newer route.
  let loadToken = 0;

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
    try {
      const [summaries, rows, noticeRaw] = await Promise.all([
        listBatches(),
        listItems(batchId),
        getSetting(bulkNoticeKey(batchId)).catch(() => null),
      ]);
      if (token !== loadToken) return;
      batchDetail = summaries.find((b) => b.id === batchId) ?? null;
      items = rows;
      bulkNotice = parseBulkNotice(noticeRaw);
      const documents = rows.filter((item) => item.itemType === "document");
      const counts = await Promise.all(
        documents.map(async (item) => {
          const detail = await getItem(item.id);
          return [item.id, detail.pages.length] as const;
        }),
      );
      if (token !== loadToken) return;
      pageCounts = Object.fromEntries(counts);
    } catch (error) {
      if (token !== loadToken) return;
      batchError = message(error);
    } finally {
      if (token === loadToken) batchLoading = false;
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
    openItemLoading = true;
    openItem = null;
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

  function loadRoute(next: Route): void {
    switch (next.screen) {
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

  async function submitRename(id: string): Promise<void> {
    const invalid = validationMessage(editName);
    editError = invalid;
    if (invalid || rowBusy) return;
    rowBusy = true;
    try {
      await renameBatch(id, editName.trim());
      editingId = null;
      editName = "";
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
      await loadBatches();
    } catch (error) {
      // Surface the failure on the row being deleted.
      editingId = id;
      editError = message(error);
    } finally {
      rowBusy = false;
    }
  }

  async function submitNewItem(
    batchId: string,
    itemType: "document" | "photo" | "interview",
  ): Promise<void> {
    if (itemBusy) return;
    itemBusy = true;
    batchError = null;
    captureNotice = null;
    try {
      // Capture first: a document or photo record is created only when the
      // camera returned at least one image, so a cancelled shot leaves no
      // empty item behind. The GPS setting travels on this first capture
      // too, and a missing fix shows the same notice as the item screens.
      if (itemType === "document") {
        const first = await captureFirstDocument();
        if (first.paths.length === 0) return;
        if (first.noFix) captureNotice = s.gpsNoFixNotice;
        const item = await createItem(batchId, "document", new Date().toISOString(), "{}");
        for (const path of first.paths) await addPage(item.id, path);
        go({ screen: "document", itemId: item.id });
      } else if (itemType === "photo") {
        const first = await captureFirstPhoto();
        if (!first.path) return;
        if (first.noFix) captureNotice = s.gpsNoFixNotice;
        const item = await createItem(batchId, "photo", new Date().toISOString(), "{}");
        await registerFile(item.id, "original", first.path);
        go({ screen: "photo", itemId: item.id });
      } else {
        const item = await createItem(batchId, itemType, new Date().toISOString(), "{}");
        go({ screen: "interview", itemId: item.id });
      }
    } catch (error) {
      if (isCancelled(error)) return;
      batchError = message(error);
    } finally {
      itemBusy = false;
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
      syncFromHash();
    }
    void init();
    const unsubscribeLang = subscribeLang(() => {
      langCur = getLang();
    });
    window.addEventListener("hashchange", syncFromHash);
    return () => {
      window.removeEventListener("hashchange", syncFromHash);
      unsubscribeLang();
    };
  });
</script>

<main>
  <h1>{s.appTitle}</h1>
  <p>{s.versionLabel} {appVersion}</p>

  {#key langCur}
  {#if route.screen === "batches"}
    <section aria-label={s.batches}>
      <h2>{s.batches}</h2>
      <form
        onsubmit={(event) => {
          event.preventDefault();
          void submitCreate();
        }}
      >
        <label>
          {s.batchNamePrompt}
          <input
            type="text"
            bind:value={newName}
            placeholder={s.batchNamePlaceholder}
            maxlength={100}
            disabled={creating}
          />
        </label>
        <button type="submit" disabled={creating}>{s.createBatch}</button>
      </form>
      {#if createError}
        <p class="error" role="alert">{createError}</p>
      {/if}
      {#if batchesLoading}
        <p>{s.loading}</p>
      {:else if batchesError}
        <p class="error" role="alert">{s.loadError}</p>
        <button onclick={() => void loadBatches()}>{s.retry}</button>
      {:else if batches.length === 0}
        <p>{s.noBatches}</p>
      {:else}
        <ul>
          {#each batches as batch (batch.id)}
            <li>
              <a href={hashFor({ screen: "batch", batchId: batch.id })}>{batch.name}</a>
              <span> · {formatItemDate(batch.createdAt)}</span>
              <span> · {batch.itemCount} {s.itemsCount}</span>
              <span> · {s.spaceUsed}: {formatSpace(batch.spaceBytes)}</span>
              {#if editingId === batch.id}
                <form
                  onsubmit={(event) => {
                    event.preventDefault();
                    void submitRename(batch.id);
                  }}
                >
                  <input type="text" bind:value={editName} maxlength={100} disabled={rowBusy} />
                  <button type="submit" disabled={rowBusy}>{s.save}</button>
                  <button
                    type="button"
                    disabled={rowBusy}
                    onclick={() => {
                      editingId = null;
                      editError = null;
                    }}>{s.cancel}</button
                  >
                </form>
                {#if editError}
                  <p class="error" role="alert">{editError}</p>
                {/if}
              {:else}
                <button onclick={() => beginRename(batch)} disabled={rowBusy}>{s.rename}</button>
                <button
                  onclick={() => void submitDelete(batch.id)}
                  disabled={rowBusy || batch.itemCount > 0}
                  title={batch.itemCount > 0 ? s.deleteBatchDisabled : undefined}
                >
                  {s.delete}
                </button>
                {#if batch.itemCount > 0}
                  <span class="hint">{s.deleteBatchDisabled}</span>
                {/if}
              {/if}
            </li>
          {/each}
        </ul>
      {/if}
      <p><a href={hashFor({ screen: "settings" })}>{s.settings}</a></p>
    </section>
  {:else if route.screen === "batch" || route.screen === "export"}
    <section aria-label={s.batch}>
      <p><a href={hashFor({ screen: "batches" })}>{s.backToBatches}</a></p>
      {#if batchLoading}
        <p>{s.loading}</p>
      {:else if batchError || !batchDetail}
        <p class="error" role="alert">{batchError ?? s.loadError}</p>
        <button
          onclick={() => {
            if (route.screen === "batch" || route.screen === "export") void loadBatch(route.batchId);
          }}>{s.retry}</button
        >
      {:else if batchDetail}
        {@const detail = batchDetail}
        <h2>{detail.name}</h2>
        <p>{s.spaceUsed}: {formatSpace(detail.spaceBytes)}</p>
        {#if bulkNotice && route.screen === "batch"}
          <p role="status">
            {formatBulkDeletedNotice(bulkNotice.count, bulkNotice.packageCreatedAt, langCur)}
          </p>
          <button onclick={() => void dismissBulkNotice(detail.id)}>{s.dismiss}</button>
        {/if}
        {#if route.screen === "export"}
          <ExportScreen batchId={detail.id} />
        {:else}
          <div class="buttons">
            <button
              onclick={() => void submitNewItem(detail.id, "document")}
              disabled={itemBusy}>{s.newDocument}</button
            >
            <button
              onclick={() => void submitNewItem(detail.id, "photo")}
              disabled={itemBusy}>{s.newPhoto}</button
            >
            <button
              onclick={() => void submitNewItem(detail.id, "interview")}
              disabled={itemBusy}>{s.newInterview}</button
            >
            <button onclick={() => go({ screen: "export", batchId: detail.id })}>
              {s.export}
            </button>
          </div>
          {#if batchError}
            <p class="error" role="alert">{batchError}</p>
          {/if}
          {#if captureNotice}
            <p class="hint" role="status">{captureNotice}</p>
          {/if}
          {#if items.length === 0}
            <p>{s.noItems}</p>
          {:else}
            <ul>
              {#each items as item (item.id)}
                <li>
                  <a
                    class="item-link"
                    href={hashFor(
                      item.itemType === "document"
                        ? { screen: "document", itemId: item.id }
                        : item.itemType === "photo"
                          ? { screen: "photo", itemId: item.id }
                          : { screen: "interview", itemId: item.id },
                    )}
                  >
                    <span aria-hidden="true">{itemTypeIcon(item.itemType)}</span>
                    {itemTypeLabel(item.itemType, langCur)} ·
                    {resolveItemTitle(item.itemType, item.title, langCur)}
                    {#if itemState(item)}
                      · {itemState(item)}
                    {/if}
                    · {formatItemDate(item.capturedAt)}
                  </a>
                </li>
              {/each}
            </ul>
          {/if}
        {/if}
      {/if}
    </section>
  {:else if route.screen === "document" || route.screen === "photo" || route.screen === "interview"}
    <section
      aria-label={route.screen === "document"
        ? s.newDocument
        : route.screen === "photo"
          ? s.newPhoto
          : s.newInterview}
    >
      {#if openItemLoading}
        <p>{s.loading}</p>
      {:else if openItem}
        <p>
          <a href={hashFor({ screen: "batch", batchId: openItem.batchId })}>
            {s.backToBatches}
          </a>
        </p>
        <h2>
          {itemTypeIcon(openItem.itemType)}
          {resolveItemTitle(
            openItem.itemType,
            typeof openItem.metadata === "object" &&
              openItem.metadata !== null &&
              "title" in openItem.metadata
              ? String((openItem.metadata as { title: unknown }).title ?? "")
              : "",
            langCur,
          )}
        </h2>
        {#if route.screen === "document"}
          <DocumentScreen
            item={openItem}
            refresh={() => (openItem ? loadItem(openItem.id) : Promise.resolve())}
            goBatch={() => go({ screen: "batch", batchId: openItem?.batchId ?? "" })}
          />
        {:else if route.screen === "photo"}
          <PhotoScreen
            item={openItem}
            refresh={() => (openItem ? loadItem(openItem.id) : Promise.resolve())}
            goBatch={() => go({ screen: "batch", batchId: openItem?.batchId ?? "" })}
          />
        {:else}
          <InterviewScreen
            item={openItem}
            refresh={() => (openItem ? loadItem(openItem.id) : Promise.resolve())}
            goBatch={() => go({ screen: "batch", batchId: openItem?.batchId ?? "" })}
          />
        {/if}
      {:else}
        <p class="error" role="alert">{s.loadError}</p>
        <p><a href={hashFor({ screen: "batches" })}>{s.backToBatches}</a></p>
      {/if}
    </section>
  {:else if route.screen === "settings"}
    <section aria-label={s.settings}>
      <p><a href={hashFor({ screen: "batches" })}>{s.backToBatches}</a></p>
      <SettingsScreen />
    </section>
  {/if}
  {/key}
</main>

<style>
  main {
    display: flex;
    flex-direction: column;
    align-items: center;
    min-height: 100vh;
    gap: 0.5rem;
    font-family: system-ui, sans-serif;
    padding-top: calc(1rem + env(safe-area-inset-top, 0px));
    padding-right: 1rem;
    /* Last content scrolls above the navigation bar: the inset when the
       WebView reports it, plus a 48 px fallback for Android when it reads 0. */
    padding-bottom: calc(48px + env(safe-area-inset-bottom, 0px));
    padding-left: 1rem;
  }

  h1 {
    font-size: 2rem;
    margin: 0;
  }

  h2 {
    font-size: 1.25rem;
    margin: 1rem 0 0;
  }

  p {
    margin: 0;
    color: #555;
  }

  section {
    width: min(28rem, 100%);
  }

  form {
    display: flex;
    flex-wrap: wrap;
    gap: 0.5rem;
    margin-top: 0.5rem;
    align-items: end;
  }

  label {
    display: flex;
    flex-direction: column;
    gap: 0.25rem;
    flex: 1 1 12rem;
  }

  input {
    padding: 0.5rem;
    font-size: 1rem;
  }

  .buttons {
    display: flex;
    flex-wrap: wrap;
    gap: 0.5rem;
    margin-top: 0.5rem;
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

  ul {
    margin: 0.5rem 0;
    padding-left: 1.25rem;
  }

  li {
    margin-bottom: 0.5rem;
  }
</style>
