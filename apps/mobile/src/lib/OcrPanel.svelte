<!-- T42 S7 on-demand «Reconocer texto» panel (D2/D3).

  Runs `recognize_text` on the target's current image (the edited file
  when it exists, else the original — resolved by the caller with
  `resolveOcrSourcePath`, the same image the viewer shows), saves the
  result with `setOcrText`, and shows the saved text on reopen without
  re-running. Everything injectable for tests; the screens own only
  the open state. -->
<script lang="ts">
  import { currentStrings, getLang } from "./i18n";
  import { friendlyBackendError } from "./errors";
  import Icon from "./ui/Icon.svelte";
  import { recognizeText, type OcrResult } from "./capture";
  import { getOcrText, setOcrText, type OcrText } from "./store";
  import { listModels, type ModelInfo } from "./models";
  import { isOcrInstalled } from "./models-download";
  import { isAutoRecognizedText, shouldAutoRunOnOpen } from "./ocr";

  interface Props {
    /** Page id (documents) or item id (photos): the OCR store key. */
    targetId: string;
    /** Current image native path (edited wins, else original). */
    srcPath: string;
    onClose: () => void;
    /** Injectable for tests; defaults to the native `recognizeText`. */
    recognizeFn?: (path: string) => Promise<OcrResult>;
    /** Injectable for tests; defaults to the native `getOcrText`. */
    getFn?: (targetId: string) => Promise<OcrText | null>;
    /** Injectable for tests; defaults to the native `setOcrText`. */
    setFn?: (
      targetId: string,
      text: string,
      modelId: string,
      modelVersion: string,
      modelSha256: string,
    ) => Promise<boolean | void>;
    /** Injectable for tests; defaults to the native `listModels`. */
    modelsFn?: () => Promise<ModelInfo[]>;
    /** One-tap run: true only when the user's menu tap opened the panel
     * (D2: never automatic at capture). The panel auto-starts
     * recognition at most once per mount, and only when
     * `shouldAutoRunOnOpen` agrees (installed, no saved text). */
    autoRun?: boolean;
    /**
     * I4 S12: the Texto tab embeds one panel per page with no dismiss
     * action (the tab owns visibility), so the header close button is
     * opt-out. Standalone uses keep it.
     */
    closable?: boolean;
  }

  let {
    targetId,
    srcPath,
    onClose,
    recognizeFn = recognizeText,
    getFn = getOcrText,
    setFn = setOcrText,
    modelsFn = listModels,
    autoRun = false,
    closable = true,
  }: Props = $props();
  const s = currentStrings();

  let installed = $state(false);
  let text = $state<string | null>(null);
  /** T51 S7 true when the shown text came from the automatic fast run. */
  let fastText = $state(false);
  /** T52 S4/S7 true when the last run returned a partial page. */
  let partial = $state(false);
  let busy = $state(false);
  let loading = $state(true);
  let error = $state<string | null>(null);
  let copied = $state(false);
  let textEl: HTMLTextAreaElement | null = $state(null);
  /** One-tap guard: the menu-tap run fires at most once per mount. */
  let autoRan = false;

  // Saved text (if any) shows on open without re-running; a missing
  // model only gates the recognize action, never the saved text.
  $effect(() => {
    void (async () => {
      loading = true;
      error = null;
      try {
        const [entries, saved] = await Promise.all([
          modelsFn().catch(() => [] as ModelInfo[]),
          getFn(targetId).catch(() => null),
        ]);
        installed = isOcrInstalled(entries);
        text = saved?.text ?? null;
        // T52 S4/S7: saved text carries no partial flag (the store
        // keeps the text only), so reopening never shows the note;
        // only a fresh partial run sets it below.
        partial = false;
        // T51 S6/S7 the panel shows text from either model; fast text
        // gets the auto note, and «Volver a reconocer» below always
        // runs the full model (no `model` arg, like the manual action).
        fastText = isAutoRecognizedText(saved);
      } catch (failure) {
        error = friendlyBackendError(failure, getLang());
        installed = false;
      } finally {
        loading = false;
      }
      // One-tap run: the menu tap that opened the panel starts
      // recognition when the model is installed and nothing was saved
      // yet; saved text just shows (no re-run, D2/D3) and a missing
      // model shows the Modelos hint. Any other opener leaves
      // `autoRun` false and the panel behaves as before.
      if (!autoRan) {
        autoRan = true;
        if (autoRun && shouldAutoRunOnOpen({ installed, hasSavedText: text != null, busy })) {
          await runRecognize();
        }
      }
    })();
  });

  async function runRecognize(): Promise<void> {
    if (busy || !installed) return;
    busy = true;
    error = null;
    copied = false;
    partial = false;
    try {
      const result = await recognizeFn(srcPath);
      // Verifier S4/S7: an empty truncated result (budget exhausted
      // before any batch) must never overwrite saved text — keep the
      // shown text and surface a clear reason instead.
      if (result.truncated === true && (result.text ?? "").trim() === "") {
        error =
          getLang() === "es"
            ? "Reconocimiento parcial sin texto: se conservó el texto guardado."
            : "Empty partial recognition: kept the saved text.";
        return;
      }
      await setFn(targetId, result.text, result.modelId, result.modelVersion, result.modelSha256);
      text = result.text;
      // T52 S4/S7: the partial note follows the fresh result only.
      partial = result.truncated === true;
      // Manual recognition always uses the full model, so the auto
      // note goes away even when fast text showed before (T51 S6:
      // the manual always replaces the auto).
      fastText = false;
    } catch (failure) {
      error = friendlyBackendError(failure, getLang());
    } finally {
      busy = false;
    }
  }

  async function copyText(): Promise<void> {
    if (text == null || busy) return;
    try {
      await navigator.clipboard.writeText(text);
      copied = true;
    } catch {
      // No clipboard in this webview: leave the text selected so the
      // user copies it by hand instead of showing «Copiado».
      copied = false;
      textEl?.focus();
      textEl?.select();
    }
  }
</script>

<div class="ocr-panel">
  <div class="ocr-head">
    <strong>{s.recognizeText}</strong>
    {#if closable}
      <button type="button" class="btn btn-ghost ocr-close" onclick={onClose}>
        {s.ocrClose}
      </button>
    {/if}
  </div>
  {#if loading}
    <p class="loading" role="status">{s.loading}</p>
  {:else}
    {#if !installed}
      <p class="meta" role="note">{s.ocrModelMissing}</p>
    {/if}
    {#if busy}
      <p class="loading" role="status">{s.recognizingText}</p>
    {/if}
    {#if text != null}
      <p class="meta ocr-label">{s.ocrTextLabel}</p>
      {#if fastText}
        <p class="meta" role="note">{s.ocrAutoFastNote}</p>
      {/if}
      {#if partial}
        <p class="meta" role="note">{s.ocrPartialNote}</p>
      {/if}
      <textarea
        class="ocr-text"
        readonly
        rows={8}
        value={text}
        aria-label={s.ocrTextLabel}
        bind:this={textEl}
      ></textarea>
    {/if}
    {#if text == null}
      {#if installed}
        <div class="row-actions">
          <button
            type="button"
            class="btn btn-secondary"
            onclick={() => void runRecognize()}
            disabled={busy}
          >
            {s.recognizeText}
          </button>
        </div>
      {/if}
    {:else}
      <div class="row-actions">
        <button
          type="button"
          class="btn btn-secondary"
          onclick={() => void copyText()}
          disabled={busy}
        >
          {copied ? s.ocrCopied : s.ocrCopy}
        </button>
        {#if installed}
          <button
            type="button"
            class="btn btn-ghost"
            onclick={() => void runRecognize()}
            disabled={busy}
          >
            {s.ocrRecognizeAgain}
          </button>
        {/if}
      </div>
    {/if}
  {/if}
  {#if error}
    <div class="banner banner-danger" role="alert">
      <Icon name="warning" size={18} /><span>{error}</span>
      <button type="button" class="btn btn-ghost ocr-retry" onclick={() => void runRecognize()}>
        {s.retry}
      </button>
    </div>
  {/if}
</div>

<style>
  .ocr-panel {
    display: flex;
    flex-direction: column;
    gap: var(--sp-2);
    padding: var(--sp-2);
    border: 1px solid var(--hair);
    border-radius: var(--r10);
    background: var(--elevated);
  }

  .ocr-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: var(--sp-2);
  }

  .ocr-close {
    flex: none;
  }

  .ocr-label {
    margin: 0;
  }

  /* Selectable + scrollable recognized text (D3). */
  .ocr-text {
    width: 100%;
    max-height: 12rem;
    overflow-y: auto;
    resize: vertical;
    user-select: text;
    -webkit-user-select: text;
  }

  .ocr-retry {
    flex: none;
    margin-left: auto;
  }
</style>
