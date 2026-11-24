<script lang="ts">
  import { untrack } from "svelte";
  import { currentStrings } from "./i18n";
  import {
    clampQuadPoint,
    defaultInsetQuad,
    isUsableQuad,
    pointsFromEditQuad,
    resolveInitialPerspectiveQuad,
    buildEditOptions,
    type EditMode,
  } from "./quad-editor";
  import { parseEditFilter, type EditFilter, type Point } from "./image-edit";
  import { suggestCorners, type EditOptions, type EditQuad, type SuggestCornersResult } from "./capture";

  interface Props {
    busy: boolean;
    onApply: (options: EditOptions) => void;
    onClose: () => void;
    /**
     * T8 S6a: show the Original/Enhanced/B&W selector. Document pages
     * only; photos keep the prop off and always send `original` (the
     * pre-filter pipeline).
     */
    showFilter?: boolean;
    /** Filter persisted with the page edit; re-editing shows this one. */
    initialFilter?: EditFilter;
    /** Screen-size preview URL for the quad overlay (null hides it). */
    previewSrc?: string | null;
    /** Native path for `suggest_corners` (null skips the suggestion). */
    srcPath?: string | null;
    /** True when the page already has an edited file. */
    hasPriorEdit?: boolean;
    /** Prior quad for re-editing (null starts from suggestion/inset). */
    initialQuad?: EditQuad | null;
    /** Injectable for tests; defaults to the native `suggestCorners`. */
    suggestFn?: (path: string) => Promise<SuggestCornersResult>;
  }

  let {
    busy,
    onApply,
    onClose,
    showFilter = false,
    initialFilter = "original",
    previewSrc = null,
    srcPath = null,
    hasPriorEdit = false,
    initialQuad = null,
    suggestFn = suggestCorners,
  }: Props = $props();
  const s = currentStrings();

  let quarterTurns = $state(0);
  let straighten = $state(0);
  let useCrop = $state(false);
  // The editor instance is recreated on every open, so the initial
  // filter is read once (untrack: later prop identity must not reset
  // the user's in-progress choice).
  let filter = $state<EditFilter>(untrack(() => parseEditFilter(initialFilter)));
  let cropX = $state(0);
  let cropY = $state(0);
  let cropW = $state(100);
  let cropH = $state(100);

  // T10 S6c perspective state. The prior quad (re-edit) wins; otherwise
  // the suggestion preloads the handles; otherwise the inset default.
  // The suggestion never auto-applies: the user must still tap Apply.
  let mode = $state<EditMode>("rectangle");
  let quad = $state<[Point, Point, Point, Point]>(defaultInsetQuad());
  let fromSuggestion = $state(false);
  let suggesting = $state(false);
  let suggestTried = $state(false);
  let dragged = $state<number | null>(null);
  let previewBox: HTMLDivElement | null = $state(null);

  // Seed from the prior quad (re-edit) when provided.
  $effect(() => {
    if (initialQuad) {
      try {
        const pts = pointsFromEditQuad(initialQuad);
        if (isUsableQuad(pts)) {
          quad = pts;
        }
      } catch {
        // Keep the inset default on malformed input.
      }
    }
  });

  async function runSuggestion(): Promise<void> {
    if (suggestTried || hasPriorEdit || !srcPath) return;
    suggestTried = true;
    suggesting = true;
    try {
      const result = await suggestFn(srcPath);
      const suggestion = result?.quad ? pointsFromEditQuad(result.quad) : null;
      const resolved = resolveInitialPerspectiveQuad({
        priorQuad: initialQuad ? pointsFromEditQuad(initialQuad) : null,
        suggestion,
      });
      // Only adopt the suggestion when the user has not dragged yet:
      // a late response must not clobber manual corners.
      if (!userDragged) {
        quad = resolved.quad;
        fromSuggestion = resolved.fromSuggestion;
      }
    } catch {
      // Offline or native missing: stay on the inset default.
    } finally {
      suggesting = false;
    }
  }

  let userDragged = $state(false);

  // Opening the editor for a new page (no prior edit) preloads the
  // suggestion in the background so entering perspective mode is instant.
  $effect(() => {
    if (!hasPriorEdit && srcPath && !initialQuad && !suggestTried) {
      void runSuggestion();
    }
  });

  function enterPerspective(): void {
    mode = "perspective";
    if (!userDragged && !suggestTried && !hasPriorEdit && srcPath) {
      void runSuggestion();
    }
  }

  function pointFromEvent(event: PointerEvent): Point | null {
    if (!previewBox) return null;
    const rect = previewBox.getBoundingClientRect();
    if (rect.width <= 0 || rect.height <= 0) return null;
    const x = (event.clientX - rect.left) / rect.width;
    const y = (event.clientY - rect.top) / rect.height;
    return clampQuadPoint({ x, y });
  }

  function onHandlePointerDown(index: number, event: PointerEvent): void {
    if (busy) return;
    userDragged = true;
    fromSuggestion = false;
    dragged = index;
    try {
      (event.currentTarget as HTMLElement)?.setPointerCapture?.(event.pointerId);
    } catch {
      // Pointer capture is best-effort (mouse vs touch).
    }
    const p = pointFromEvent(event);
    if (p) {
      const next = [...quad] as [Point, Point, Point, Point];
      next[index] = p;
      quad = next;
    }
  }

  function onHandlePointerMove(index: number, event: PointerEvent): void {
    if (dragged !== index) return;
    const p = pointFromEvent(event);
    if (p) {
      const next = [...quad] as [Point, Point, Point, Point];
      next[index] = p;
      quad = next;
    }
  }

  function onHandlePointerUp(index: number): void {
    if (dragged === index) dragged = null;
  }

  function quadPointsAttr(): string {
    return quad.map((p) => `${(p.x * 100).toFixed(2)},${(p.y * 100).toFixed(2)}`).join(" ");
  }

  let quadOk = $derived(isUsableQuad(quad));

  function submit(): void {
    const options = buildEditOptions({
      mode,
      rotationDegrees: quarterTurns * 90,
      straightenDegrees: straighten || 0,
      useCrop,
      crop: { x: cropX, y: cropY, width: cropW, height: cropH },
      quad,
      filter,
      showFilter,
    });
    // Perspective never sends a stale rect: the builder omits `crop`
    // in perspective mode and omits `quad` in rectangle mode.
    // An invalid quad never reaches the native side: Apply stays disabled.
    if (mode === "perspective" && !quadOk) return;
    onApply(options);
  }
</script>

<div class="editor">
  <div class="row" role="group" aria-label={s.editMode}>
    <button
      type="button"
      disabled={busy}
      aria-pressed={mode === "rectangle"}
      class:active={mode === "rectangle"}
      onclick={() => (mode = "rectangle")}>{s.editModeRect}</button
    >
    <button
      type="button"
      disabled={busy}
      aria-pressed={mode === "perspective"}
      class:active={mode === "perspective"}
      onclick={enterPerspective}>{s.editModePersp}</button
    >
  </div>
  <div class="row">
    <button
      type="button"
      disabled={busy}
      onclick={() => {
        quarterTurns = (quarterTurns + 1) % 4;
      }}>{s.rotate90} ({quarterTurns * 90}°)</button
    >
    <button type="button" disabled={busy} onclick={() => (quarterTurns = 0)}>0°</button>
  </div>
  <label>
    {s.straighten}
    <input
      type="number"
      min="-15"
      max="15"
      step="0.5"
      bind:value={straighten}
      disabled={busy}
    />
  </label>
  {#if mode === "rectangle"}
    <label class="check">
      <input type="checkbox" bind:checked={useCrop} disabled={busy} />
      {s.useCrop}
    </label>
    {#if useCrop}
      <div class="grid">
        <label>{s.cropX}<input type="number" min="0" max="100" bind:value={cropX} disabled={busy} /></label>
        <label>{s.cropY}<input type="number" min="0" max="100" bind:value={cropY} disabled={busy} /></label>
        <label>{s.cropW}<input type="number" min="1" max="100" bind:value={cropW} disabled={busy} /></label>
        <label>{s.cropH}<input type="number" min="1" max="100" bind:value={cropH} disabled={busy} /></label>
      </div>
    {/if}
  {:else}
    <p class="hint">{s.quadHint}</p>
    {#if suggesting}
      <p class="hint" role="status">{s.suggestingCorners}</p>
    {:else if fromSuggestion}
      <p class="hint" role="status">{s.cornersSuggested}</p>
    {/if}
    {#if previewSrc}
      <div class="preview" bind:this={previewBox}>
        <img src={previewSrc} alt="" draggable="false" />
        <svg viewBox="0 0 100 100" preserveAspectRatio="none" aria-hidden="true">
          <polygon points={quadPointsAttr()} class="quad" />
          {#each quad as corner, i}
            <circle cx={corner.x * 100} cy={corner.y * 100} r="1.2" class="dot" />
          {/each}
        </svg>
        {#each quad as corner, i}
          <button
            type="button"
            class="handle"
            class:dragged={dragged === i}
            style={`left: ${(corner.x * 100).toFixed(2)}%; top: ${(corner.y * 100).toFixed(2)}%;`}
            disabled={busy}
            aria-label={`E${i + 1} ${(corner.x * 100).toFixed(0)}%, ${(corner.y * 100).toFixed(0)}%`}
            onpointerdown={(event) => onHandlePointerDown(i, event)}
            onpointermove={(event) => onHandlePointerMove(i, event)}
            onpointerup={() => onHandlePointerUp(i)}
            onpointercancel={() => onHandlePointerUp(i)}
          >{i + 1}</button>
        {/each}
        {#if dragged !== null && previewSrc}
          {@const loupeCorner = quad[dragged]}
          <div
            class="loupe"
            style={`
              background-image: url(\"${previewSrc}\");
              background-position: ${(loupeCorner.x * 100).toFixed(1)}% ${(loupeCorner.y * 100).toFixed(1)}%;
            `}
            aria-hidden="true"
          ></div>
        {/if}
      </div>
    {:else}
      <div class="grid">
        {#each quad as corner, i}
          <label>E{i + 1} x<input type="number" min="0" max="100" step="0.5" value={(corner.x * 100).toFixed(1)} disabled={busy} oninput={(e) => {
            const v = parseFloat((e.currentTarget as HTMLInputElement).value);
            if (!Number.isNaN(v)) {
              const next = [...quad] as [Point, Point, Point, Point];
              next[i] = clampQuadPoint({ x: v / 100, y: next[i].y });
              quad = next;
              userDragged = true;
              fromSuggestion = false;
            }
          }} /></label>
          <label>E{i + 1} y<input type="number" min="0" max="100" step="0.5" value={(corner.y * 100).toFixed(1)} disabled={busy} oninput={(e) => {
            const v = parseFloat((e.currentTarget as HTMLInputElement).value);
            if (!Number.isNaN(v)) {
              const next = [...quad] as [Point, Point, Point, Point];
              next[i] = clampQuadPoint({ x: next[i].x, y: v / 100 });
              quad = next;
              userDragged = true;
              fromSuggestion = false;
            }
          }} /></label>
        {/each}
      </div>
    {/if}
    {#if !quadOk}
      <p class="error" role="alert">{s.quadInvalid}</p>
    {/if}
  {/if}
  {#if showFilter}
    <fieldset>
      <legend>{s.filterLabel}</legend>
      <label class="check">
        <input type="radio" name="edit-filter" value="original" bind:group={filter} disabled={busy} />
        {s.filterOriginal}
      </label>
      <label class="check">
        <input type="radio" name="edit-filter" value="enhanced" bind:group={filter} disabled={busy} />
        {s.filterEnhanced}
      </label>
      <label class="check">
        <input type="radio" name="edit-filter" value="bw" bind:group={filter} disabled={busy} />
        {s.filterBw}
      </label>
    </fieldset>
  {/if}
  <div class="row">
    <button type="button" disabled={busy || (mode === "perspective" && !quadOk)} onclick={submit}>{s.applyEdit}</button>
    <button type="button" disabled={busy} onclick={onClose}>{s.cancel}</button>
  </div>
</div>

<style>
  .editor {
    display: flex;
    flex-direction: column;
    gap: 0.5rem;
    border: 1px solid #ccc;
    padding: 0.5rem;
    margin-top: 0.5rem;
  }

  .row {
    display: flex;
    gap: 0.5rem;
    flex-wrap: wrap;
  }

  .grid {
    display: grid;
    grid-template-columns: 1fr 1fr;
    gap: 0.5rem;
  }

  label {
    display: flex;
    flex-direction: column;
    gap: 0.25rem;
  }

  .check {
    flex-direction: row;
    align-items: center;
  }

  fieldset {
    display: flex;
    gap: 0.5rem;
    flex-wrap: wrap;
    border: 1px solid #ccc;
    padding: 0.5rem;
    margin: 0;
  }

  fieldset label {
    flex-direction: row;
    align-items: center;
  }

  input {
    padding: 0.5rem;
    font-size: 1rem;
  }

  button {
    padding: 0.5rem 1rem;
    font-size: 1rem;
  }

  button.active {
    outline: 2px solid currentColor;
  }

  .hint {
    margin: 0;
    font-size: 0.85rem;
    color: #555;
  }

  .error {
    color: #ff7a7a;
  }

  .preview {
    position: relative;
    touch-action: none;
    user-select: none;
  }

  .preview img {
    display: block;
    width: 100%;
    height: auto;
    pointer-events: none;
  }

  .preview svg {
    position: absolute;
    inset: 0;
    width: 100%;
    height: 100%;
    pointer-events: none;
  }

  .preview .quad {
    fill: rgba(0, 128, 255, 0.12);
    stroke: #08f;
    stroke-width: 0.8;
    vector-effect: non-scaling-stroke;
  }

  .preview .dot {
    fill: #08f;
  }

  .handle {
    position: absolute;
    transform: translate(-50%, -50%);
    min-width: 44px;
    min-height: 44px;
    width: 44px;
    height: 44px;
    padding: 0;
    border-radius: 50%;
    border: 2px solid #08f;
    background: rgba(255, 255, 255, 0.9);
    color: #000;
    font-weight: bold;
    touch-action: none;
    cursor: grab;
  }

  .handle.dragged {
    background: #08f;
    color: #fff;
    cursor: grabbing;
  }

  .loupe {
    position: absolute;
    left: 0.5rem;
    top: 0.5rem;
    width: 96px;
    height: 96px;
    border: 2px solid #08f;
    border-radius: 50%;
    background-repeat: no-repeat;
    background-size: 200% 200%;
    pointer-events: none;
  }
</style>
