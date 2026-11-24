<script lang="ts">
  import { untrack } from "svelte";
  import { currentStrings } from "./i18n";
  import Icon from "./ui/Icon.svelte";
  import {
    clampQuadPoint,
    defaultInsetQuad,
    isUsableQuad,
    pointsFromEditQuad,
    resolveInitialPerspectiveQuad,
    buildEditOptions,
    type EditMode,
  } from "./quad-editor";
  import { parseEditFilter, type EditFilter, type Point, type Rect } from "./image-edit";
  import {
    clampCropRect,
    cropRectToPercent,
    defaultFullCrop,
    dragCropRect,
    type CropHandle,
  } from "./crop-box";
  import {
    PX_PER_DEGREE,
    STRAIGHTEN_MAX,
    STRAIGHTEN_MIN,
    angleFromDrag,
    clampStraightenAngle,
    formatStraightenAngle,
    snapStraightenAngle,
  } from "./straighten-dial";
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
    /** Screen-size preview URL for the overlays (null shows a skeleton). */
    previewSrc?: string | null;
    /** Native path for `suggest_corners` (null skips the suggestion). */
    srcPath?: string | null;
    /** True when the page already has an edited file. */
    hasPriorEdit?: boolean;
    /** Prior quad for re-editing (null starts from suggestion/inset). */
    initialQuad?: EditQuad | null;
    /** Error from the last apply (banner); null hides it. */
    error?: string | null;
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
    error = null,
    suggestFn = suggestCorners,
  }: Props = $props();
  const s = currentStrings();

  let quarterTurns = $state(0);
  let straighten = $state(0);
  // No crop is sent until the user drags the box: rectangle mode with
  // no changes builds exactly the legacy EditOptions (no crop key).
  let crop = $state<Rect>(defaultFullCrop());
  let cropTouched = $state(false);
  // The editor instance is recreated on every open, so the initial
  // filter is read once (untrack: later prop identity must not reset
  // the user's in-progress choice).
  let filter = $state<EditFilter>(untrack(() => parseEditFilter(initialFilter)));

  // T10 S6c perspective state. The prior quad (re-edit) wins; otherwise
  // the suggestion preloads the handles; otherwise the inset default.
  // The suggestion never auto-applies: the user must still tap Apply.
  let mode = $state<EditMode>("rectangle");
  let quad = $state<[Point, Point, Point, Point]>(defaultInsetQuad());
  let fromSuggestion = $state(false);
  let suggesting = $state(false);
  let suggestTried = $state(false);
  let dragged = $state<number | null>(null);
  let stageEl: HTMLDivElement | null = $state(null);

  interface CropDrag {
    handle: CropHandle;
    startX: number;
    startY: number;
    startRect: Rect;
    pointerId: number;
  }
  let cropDrag = $state<CropDrag | null>(null);

  interface RulerDrag {
    x0: number;
    a0: number;
    pointerId: number;
  }
  let rulerDrag = $state<RulerDrag | null>(null);

  const RULER_TICKS: number[] = Array.from({ length: 61 }, (_, i) => -15 + i * 0.5);

  function seedQuad(): [Point, Point, Point, Point] {
    if (initialQuad) {
      try {
        const pts = pointsFromEditQuad(initialQuad);
        if (isUsableQuad(pts)) return pts;
      } catch {
        // Fall through to the inset default on malformed input.
      }
    }
    return defaultInsetQuad();
  }

  // Seed from the prior quad (re-edit) when provided.
  $effect(() => {
    if (initialQuad) {
      quad = seedQuad();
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
    if (!previewSrc) return;
    mode = "perspective";
    if (!userDragged && !suggestTried && !hasPriorEdit && srcPath) {
      void runSuggestion();
    }
  }

  function resetAll(): void {
    quarterTurns = 0;
    straighten = 0;
    crop = defaultFullCrop();
    cropTouched = false;
    filter = parseEditFilter(initialFilter);
    mode = "rectangle";
    quad = seedQuad();
    fromSuggestion = false;
    userDragged = false;
    dragged = null;
    cropDrag = null;
    rulerDrag = null;
  }

  function stagePoint(event: PointerEvent): { x: number; y: number } | null {
    if (!stageEl) return null;
    const rect = stageEl.getBoundingClientRect();
    if (rect.width <= 0 || rect.height <= 0) return null;
    return {
      x: (event.clientX - rect.left) / rect.width,
      y: (event.clientY - rect.top) / rect.height,
    };
  }

  function onCropHandleDown(handle: CropHandle, event: PointerEvent): void {
    if (busy || !previewSrc) return;
    event.preventDefault();
    event.stopPropagation();
    const p = stagePoint(event);
    if (!p) return;
    cropDrag = {
      handle,
      startX: p.x,
      startY: p.y,
      startRect: { ...crop },
      pointerId: event.pointerId,
    };
    try {
      (event.currentTarget as HTMLElement)?.setPointerCapture?.(event.pointerId);
    } catch {
      // Pointer capture is best-effort (mouse vs touch).
    }
  }

  function onCropMove(event: PointerEvent): void {
    if (!cropDrag || event.pointerId !== cropDrag.pointerId) return;
    const p = stagePoint(event);
    if (!p) return;
    const next = dragCropRect(
      cropDrag.startRect,
      cropDrag.handle,
      p.x - cropDrag.startX,
      p.y - cropDrag.startY,
    );
    const changed =
      next.x !== crop.x ||
      next.y !== crop.y ||
      next.width !== crop.width ||
      next.height !== crop.height;
    if (changed) {
      crop = next;
      // A tap without travel leaves the rect untouched, so no crop
      // is sent: rectangle mode with no changes stays legacy-clean.
      cropTouched = true;
    }
  }

  function onCropUp(event: PointerEvent): void {
    if (cropDrag && event.pointerId === cropDrag.pointerId) cropDrag = null;
  }

  function onQuadHandleDown(index: number, event: PointerEvent): void {
    if (busy) return;
    event.preventDefault();
    userDragged = true;
    fromSuggestion = false;
    dragged = index;
    try {
      (event.currentTarget as HTMLElement)?.setPointerCapture?.(event.pointerId);
    } catch {
      // Pointer capture is best-effort (mouse vs touch).
    }
    const p = stagePoint(event);
    if (p) {
      const next = [...quad] as [Point, Point, Point, Point];
      next[index] = clampQuadPoint(p);
      quad = next;
    }
  }

  function onQuadMove(index: number, event: PointerEvent): void {
    if (dragged !== index) return;
    const p = stagePoint(event);
    if (p) {
      const next = [...quad] as [Point, Point, Point, Point];
      next[index] = clampQuadPoint(p);
      quad = next;
    }
  }

  function onQuadUp(index: number): void {
    if (dragged === index) dragged = null;
  }

  function onRulerDown(event: PointerEvent): void {
    if (busy || !previewSrc) return;
    event.preventDefault();
    rulerDrag = { x0: event.clientX, a0: straighten, pointerId: event.pointerId };
    try {
      (event.currentTarget as HTMLElement)?.setPointerCapture?.(event.pointerId);
    } catch {
      // Pointer capture is best-effort (mouse vs touch).
    }
  }

  function onRulerMove(event: PointerEvent): void {
    if (!rulerDrag || event.pointerId !== rulerDrag.pointerId) return;
    straighten = angleFromDrag(rulerDrag.a0, event.clientX - rulerDrag.x0, PX_PER_DEGREE);
  }

  function onRulerUp(event: PointerEvent): void {
    if (!rulerDrag || event.pointerId !== rulerDrag.pointerId) return;
    rulerDrag = null;
    // Encaje al centro: release inside ±0.5° snaps back to 0.
    straighten = snapStraightenAngle(straighten);
  }

  function onRulerKeyDown(event: KeyboardEvent): void {
    if (busy || !previewSrc) return;
    const step = event.shiftKey ? 2 : 0.5;
    let next: number | null = null;
    if (event.key === "ArrowLeft") next = straighten - step;
    else if (event.key === "ArrowRight") next = straighten + step;
    else if (event.key === "Home") next = 0;
    if (next === null) return;
    event.preventDefault();
    straighten = clampStraightenAngle(Math.round(next * 2) / 2);
  }

  function rotateLeft(): void {
    quarterTurns = (quarterTurns + 3) % 4;
  }

  function rotateRight(): void {
    quarterTurns = (quarterTurns + 1) % 4;
  }

  function quadPointsAttr(): string {
    return quad.map((p) => `${(p.x * 100).toFixed(2)},${(p.y * 100).toFixed(2)}`).join(" ");
  }

  let quadOk = $derived(isUsableQuad(quad));
  let totalRotation = $derived(quarterTurns * 90 + straighten);
  // Without a preview only quarter-turn rotation applies (rect stays
  // the full image); perspective needs visible corners to drag.
  let canApply = $derived(mode === "perspective" ? quadOk && previewSrc != null : true);

  function submit(): void {
    const options = buildEditOptions({
      mode,
      rotationDegrees: quarterTurns * 90,
      straightenDegrees: straighten || 0,
      useCrop: cropTouched,
      crop: cropRectToPercent(clampCropRect(crop)),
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

  const CROP_HANDLES: CropHandle[] = ["nw", "ne", "sw", "se", "n", "s", "e", "w"];
</script>

<section class="editor" aria-label={s.editPage}>
  <header class="topbar editor-top">
    <button type="button" class="icon-btn" onclick={onClose} disabled={busy} aria-label={s.cancel}>
      <Icon name="close" />
    </button>
    <div class="topbar-text">
      <strong>{s.editPage}</strong>
      <small>{s.originalKept}</small>
    </div>
  </header>

  {#if previewSrc}
    <div class="seg" role="group" aria-label={s.editMode}>
      <button
        type="button"
        disabled={busy}
        aria-pressed={mode === "rectangle"}
        onclick={() => (mode = "rectangle")}>{s.editModeRect}</button
      >
      <button
        type="button"
        disabled={busy}
        aria-pressed={mode === "perspective"}
        onclick={enterPerspective}>{s.editModePersp}</button
      >
    </div>
    <div
      class="ed-stage"
      class:dragging={cropDrag !== null || dragged !== null || rulerDrag !== null}
      bind:this={stageEl}
    >
      <div class="ed-rot" style={`transform: rotate(${totalRotation}deg);`}>
        <img
          src={previewSrc}
          alt=""
          draggable="false"
          class:filter-enhanced={showFilter && filter === "enhanced"}
          class:filter-bw={showFilter && filter === "bw"}
        />
      </div>
      {#if mode === "rectangle"}
        {@const box = clampCropRect(crop)}
        <div
          class="shade"
          style={`left:0;top:0;width:100%;height:${(box.y * 100).toFixed(2)}%;`}
          aria-hidden="true"
        ></div>
        <div
          class="shade"
          style={`left:0;top:${((box.y + box.height) * 100).toFixed(2)}%;width:100%;bottom:0;`}
          aria-hidden="true"
        ></div>
        <div
          class="shade"
          style={`left:0;top:${(box.y * 100).toFixed(2)}%;width:${(box.x * 100).toFixed(2)}%;height:${(box.height * 100).toFixed(2)}%;`}
          aria-hidden="true"
        ></div>
        <div
          class="shade"
          style={`left:${((box.x + box.width) * 100).toFixed(2)}%;top:${(box.y * 100).toFixed(2)}%;right:0;height:${(box.height * 100).toFixed(2)}%;`}
          aria-hidden="true"
        ></div>
        <div
          class="crop"
          style={`left:${(box.x * 100).toFixed(2)}%;top:${(box.y * 100).toFixed(2)}%;width:${(box.width * 100).toFixed(2)}%;height:${(box.height * 100).toFixed(2)}%;`}
        >
          <div
            class="crop-body"
            role="presentation"
            onpointerdown={(event) => onCropHandleDown("move", event)}
            onpointermove={onCropMove}
            onpointerup={onCropUp}
            onpointercancel={onCropUp}
          ></div>
          <div class="grid" aria-hidden="true"></div>
          {#each CROP_HANDLES as handle (handle)}
            <button
              type="button"
              class="h"
              class:edge={handle === "n" || handle === "s" || handle === "e" || handle === "w"}
              data-h={handle}
              disabled={busy}
              aria-label={s.cropHint}
              onpointerdown={(event) => onCropHandleDown(handle, event)}
              onpointermove={onCropMove}
              onpointerup={onCropUp}
              onpointercancel={onCropUp}
            ><i aria-hidden="true"></i></button>
          {/each}
        </div>
      {:else}
        <svg class="persp" viewBox="0 0 100 100" preserveAspectRatio="none" aria-hidden="true">
          <polygon points={quadPointsAttr()} vector-effect="non-scaling-stroke" />
        </svg>
        {#each quad as corner, i (i)}
          <button
            type="button"
            class="pp"
            class:dragged={dragged === i}
            style={`left: ${(corner.x * 100).toFixed(2)}%; top: ${(corner.y * 100).toFixed(2)}%;`}
            disabled={busy}
            aria-label={`E${i + 1} ${(corner.x * 100).toFixed(0)}%, ${(corner.y * 100).toFixed(0)}%`}
            onpointerdown={(event) => onQuadHandleDown(i, event)}
            onpointermove={(event) => onQuadMove(i, event)}
            onpointerup={() => onQuadUp(i)}
            onpointercancel={() => onQuadUp(i)}
          ><i aria-hidden="true"></i></button>
        {/each}
        {#if dragged !== null && previewSrc}
          {@const loupeCorner = quad[dragged]}
          <div
            class="loupe"
            style={`
              background-image: url("${previewSrc}");
              background-position: ${(loupeCorner.x * 100).toFixed(1)}% ${(loupeCorner.y * 100).toFixed(1)}%;
            `}
            aria-hidden="true"
          ><span class="loupe-tx">x {(loupeCorner.x * 100).toFixed(0)} · y {(loupeCorner.y * 100).toFixed(0)}</span></div>
        {/if}
      {/if}
      {#if mode === "rectangle"}
        <p class="ed-hint">{s.cropHint}</p>
      {:else if suggesting}
        <p class="ed-hint" role="status">{s.suggestingCorners}</p>
      {:else if fromSuggestion}
        <p class="ed-hint" role="status">{s.cornersSuggested}</p>
      {:else}
        <p class="ed-hint">{s.quadHint}</p>
      {/if}
    </div>
  {:else}
    <div class="ed-stage ed-empty">
      <div class="skeleton" aria-hidden="true"></div>
      <p class="loading" role="status">{s.previewLoading}</p>
    </div>
  {/if}

  {#if error}
    <div class="banner banner-danger" role="alert">
      <Icon name="warning" size={18} /><span>{error}</span>
    </div>
  {/if}
  {#if mode === "perspective" && previewSrc && !quadOk}
    <p class="form-error" role="alert">{s.quadInvalid}</p>
  {/if}

  <div class="ruler-block">
    <div class="ruler-head">
      <span id="ruler-label">{s.straighten} · {s.straightenHint}</span>
      <output for="ruler" class:snap={straighten === 0} aria-live="polite"
        >{formatStraightenAngle(straighten)}</output
      >
    </div>
    <div
      id="ruler"
      class="ruler"
      class:disabled={!previewSrc}
      role="slider"
      tabindex={previewSrc ? 0 : -1}
      aria-labelledby="ruler-label"
      aria-valuemin={STRAIGHTEN_MIN}
      aria-valuemax={STRAIGHTEN_MAX}
      aria-valuenow={straighten}
      aria-valuetext={`${formatStraightenAngle(straighten)}`}
      aria-disabled={!previewSrc || busy ? "true" : undefined}
      onpointerdown={onRulerDown}
      onpointermove={onRulerMove}
      onpointerup={onRulerUp}
      onpointercancel={onRulerUp}
      onkeydown={onRulerKeyDown}
    >
      <div
        class="ticks"
        style={`transform: translateX(${(-straighten * PX_PER_DEGREE).toFixed(1)}px);`}
        aria-hidden="true"
      >
        {#each RULER_TICKS as tick (tick)}
          {@const major = tick % 2 === 0}
          {@const zero = tick === 0}
          <span class="tick" class:major class:zero>
            <i></i>
            {#if tick % 5 === 0}<em>{tick}°</em>{/if}
          </span>
        {/each}
      </div>
      <span class="needle" aria-hidden="true"></span>
    </div>
  </div>

  <div class="rot-row">
    <button type="button" disabled={busy} onclick={rotateLeft} aria-label={s.rotateLeft}>
      <Icon name="rotate-left" size={20} /><span>{s.rotateLeft}</span>
    </button>
    <button type="button" disabled={busy} onclick={rotateRight} aria-label={s.rotateRight}>
      <span>{s.rotateRight}</span><Icon name="rotate-right" size={20} />
    </button>
  </div>

  {#if showFilter}
    <div class="chips" role="group" aria-label={s.filterLabel}>
      <button
        type="button"
        disabled={busy}
        aria-pressed={filter === "original"}
        onclick={() => (filter = "original")}>{s.filterOriginal}</button
      >
      <button
        type="button"
        disabled={busy}
        aria-pressed={filter === "enhanced"}
        onclick={() => (filter = "enhanced")}>{s.filterEnhanced}</button
      >
      <button
        type="button"
        disabled={busy}
        aria-pressed={filter === "bw"}
        onclick={() => (filter = "bw")}>{s.filterBw}</button
      >
    </div>
  {/if}

  <div class="edit-foot">
    <button type="button" class="btn btn-ghost" disabled={busy} onclick={resetAll}>
      {s.resetEdit}
    </button>
    <button
      type="button"
      class="btn btn-primary"
      disabled={busy || !canApply}
      onclick={submit}
    >
      <Icon name="check" size={20} />{s.applyEdit}
    </button>
  </div>
  {#if busy}
    <p class="loading" role="status">{s.applyingEdit}</p>
  {/if}
</section>

<style>
  .editor {
    display: flex;
    flex-direction: column;
    gap: var(--sp-2);
    background: var(--surface);
    border: 1px solid var(--hair);
    border-radius: var(--r12);
    padding: var(--sp-3);
    margin-top: var(--sp-2);
  }

  .editor-top {
    padding-top: 0;
    padding-bottom: 0;
  }

  /* ---- mode segmented ---- */
  .seg {
    display: flex;
    background: var(--ambient);
    border: 1px solid var(--hair);
    border-radius: var(--rfull);
    padding: 4px;
    gap: 4px;
  }

  .seg button {
    flex: 1;
    border: 0;
    border-radius: var(--rfull);
    background: transparent;
    color: var(--muted);
    min-height: var(--touch-min);
    font-size: var(--fs-base);
    font-weight: 600;
    cursor: pointer;
    padding: var(--sp-2);
  }

  .seg button[aria-pressed="true"] {
    background: var(--accent-soft);
    color: var(--text);
    box-shadow: 0 0 0 1px rgba(154, 164, 199, 0.35) inset;
  }

  /* ---- stage: full-bleed image with overlays, dimmed outside ---- */
  .ed-stage {
    position: relative;
    border-radius: var(--r10);
    overflow: hidden;
    background: #101319;
    border: 1px solid var(--hair);
    touch-action: none;
  }

  .ed-rot {
    transition: transform var(--dur-fast) ease-out;
  }

  .ed-rot img {
    display: block;
    width: 100%;
    height: auto;
    pointer-events: none;
    user-select: none;
  }

  .ed-rot img.filter-enhanced {
    filter: contrast(1.12) saturate(1.18) brightness(1.05);
  }

  .ed-rot img.filter-bw {
    filter: grayscale(1) contrast(1.1) brightness(1.03);
  }

  .ed-empty {
    display: grid;
    gap: var(--sp-2);
    padding: var(--sp-4);
    min-height: 240px;
    align-content: center;
  }

  .ed-empty .skeleton {
    min-height: 160px;
  }

  .ed-empty .loading {
    text-align: center;
  }

  .shade {
    position: absolute;
    background: rgba(4, 5, 8, 0.62);
    pointer-events: none;
  }

  .crop {
    position: absolute;
    border: 2px solid var(--accent);
    border-radius: 2px;
    box-shadow: 0 0 0 1px rgba(7, 8, 12, 0.6);
    touch-action: none;
  }

  .crop-body {
    position: absolute;
    inset: 0;
    touch-action: none;
    cursor: grab;
  }

  .crop .grid {
    position: absolute;
    inset: 0;
    opacity: 0;
    transition: opacity var(--dur-fast);
    pointer-events: none;
    background:
      linear-gradient(rgba(178, 187, 216, 0.55) 1px, transparent 1px),
      linear-gradient(90deg, rgba(178, 187, 216, 0.55) 1px, transparent 1px);
    background-size: 33.34% 33.34%;
  }

  .ed-stage.dragging .crop .grid {
    opacity: 1;
  }

  .h {
    position: absolute;
    width: var(--touch-min);
    height: var(--touch-min);
    display: flex;
    align-items: center;
    justify-content: center;
    touch-action: none;
    cursor: grab;
    background: transparent;
    border: 0;
    border-radius: var(--r8);
    padding: 0;
    min-height: var(--touch-min);
  }

  .h i {
    width: 18px;
    height: 18px;
    border-radius: 5px;
    background: var(--accent);
    border: 2px solid #07080c;
    box-shadow: 0 0 0 1px var(--accent);
    pointer-events: none;
  }

  .h.edge i {
    border-radius: 9px;
  }

  .h[data-h="nw"] { left: -24px; top: -24px; }
  .h[data-h="ne"] { right: -24px; top: -24px; }
  .h[data-h="sw"] { left: -24px; bottom: -24px; }
  .h[data-h="se"] { right: -24px; bottom: -24px; }
  .h[data-h="n"] { left: 50%; top: -24px; transform: translateX(-50%); }
  .h[data-h="s"] { left: 50%; bottom: -24px; transform: translateX(-50%); }
  .h[data-h="w"] { left: -24px; top: 50%; transform: translateY(-50%); }
  .h[data-h="e"] { right: -24px; top: 50%; transform: translateY(-50%); }

  .h:hover:not(:disabled) {
    border-color: transparent;
  }

  .persp {
    position: absolute;
    inset: 0;
    width: 100%;
    height: 100%;
    pointer-events: none;
  }

  .persp polygon {
    fill: rgba(154, 164, 199, 0.1);
    stroke: var(--accent);
    stroke-width: 2;
  }

  .pp {
    position: absolute;
    transform: translate(-50%, -50%);
    width: var(--touch-min);
    height: var(--touch-min);
    min-width: var(--touch-min);
    min-height: var(--touch-min);
    display: flex;
    align-items: center;
    justify-content: center;
    background: transparent;
    border: 0;
    border-radius: 50%;
    padding: 0;
    touch-action: none;
    cursor: grab;
  }

  .pp i {
    width: 18px;
    height: 18px;
    border-radius: 50%;
    background: var(--accent);
    border: 2px solid #07080c;
    box-shadow:
      0 0 0 1px var(--accent),
      0 0 0 7px rgba(154, 164, 199, 0.18);
    pointer-events: none;
  }

  .pp.dragged i {
    background: var(--accent-hover);
  }

  .loupe {
    position: absolute;
    left: var(--sp-2);
    top: var(--sp-2);
    width: 104px;
    height: 104px;
    border: 2px solid var(--accent-hover);
    border-radius: 50%;
    background-repeat: no-repeat;
    background-size: 200% 200%;
    background-color: #0a0c11;
    box-shadow: 0 8px 24px rgba(0, 0, 0, 0.5);
    pointer-events: none;
    z-index: 5;
  }

  .loupe-tx {
    position: absolute;
    left: 0;
    right: 0;
    bottom: 6px;
    text-align: center;
    font-size: 10px;
    color: #fff;
    text-shadow: 0 1px 3px #000;
  }

  .ed-hint {
    position: absolute;
    left: 10px;
    bottom: 8px;
    margin: 0;
    font-size: var(--fs-xs);
    color: #f0e7d2;
    background: rgba(7, 8, 12, 0.72);
    padding: 6px 10px;
    border-radius: var(--rfull);
    border: 1px solid rgba(216, 173, 106, 0.5);
    pointer-events: none;
  }

  /* ---- straighten ruler ---- */
  .ruler-block {
    display: grid;
    gap: 6px;
  }

  .ruler-head {
    display: flex;
    justify-content: space-between;
    align-items: baseline;
    gap: var(--sp-2);
  }

  .ruler-head span {
    font-size: var(--fs-xs);
    letter-spacing: var(--tracking-caps);
    text-transform: uppercase;
    color: var(--muted);
  }

  .ruler-head output {
    font-size: var(--fs-base);
    font-variant-numeric: tabular-nums;
    color: var(--text);
    font-weight: 600;
  }

  .ruler-head output.snap {
    color: var(--success);
  }

  .ruler {
    position: relative;
    height: 56px;
    background: var(--ambient);
    border: 1px solid var(--hair);
    border-radius: var(--r10);
    overflow: hidden;
    touch-action: none;
    cursor: ew-resize;
  }

  .ruler.disabled {
    opacity: 0.45;
    cursor: default;
  }

  .ticks {
    position: absolute;
    top: 0;
    bottom: 0;
    left: 50%;
    width: 1500px;
    display: flex;
    align-items: flex-end;
  }

  .tick {
    flex: none;
    width: 8px;
    text-align: center;
  }

  .tick i {
    display: block;
    width: 2px;
    height: 14px;
    background: #3a4152;
    margin: 0 auto;
    border-radius: 1px;
  }

  .tick.major i {
    height: 24px;
    background: var(--accent);
  }

  .tick.zero i {
    height: 30px;
    background: var(--success);
  }

  .tick em {
    display: block;
    font-style: normal;
    font-size: 9px;
    color: var(--muted);
    padding: 2px 0 5px;
  }

  .needle {
    position: absolute;
    left: 50%;
    top: 6px;
    bottom: 6px;
    width: 2px;
    background: var(--warning);
    transform: translateX(-50%);
  }

  .needle::before {
    content: "";
    position: absolute;
    top: -2px;
    left: 50%;
    transform: translateX(-50%);
    border: 5px solid transparent;
    border-top: 7px solid var(--warning);
  }

  /* ---- rotate + filters ---- */
  .rot-row {
    display: flex;
    gap: 10px;
  }

  .rot-row button {
    flex: 1;
    display: inline-flex;
    align-items: center;
    justify-content: center;
    gap: var(--sp-2);
    min-height: var(--touch-min);
    border-radius: var(--r10);
    border: 1px solid var(--hair);
    background: var(--raised);
    color: var(--text);
    font-size: var(--fs-sm);
    font-weight: 600;
    cursor: pointer;
    padding: var(--sp-2);
  }

  .rot-row button:hover:not(:disabled) {
    border-color: var(--accent);
  }

  .chips {
    display: flex;
    gap: var(--sp-2);
  }

  .chips button {
    flex: 1;
    min-height: var(--touch-min);
    border-radius: var(--rfull);
    border: 1px solid var(--hair);
    background: transparent;
    color: var(--secondary);
    font-size: 13px;
    font-weight: 600;
    cursor: pointer;
    padding: var(--sp-2);
  }

  .chips button[aria-pressed="true"] {
    background: var(--accent-soft);
    color: var(--text);
    border-color: var(--accent);
  }

  /* ---- foot ---- */
  .edit-foot {
    display: flex;
    gap: 10px;
    margin-top: var(--sp-1);
  }

  .edit-foot .btn-ghost {
    flex: 1;
    min-height: 52px;
  }

  .edit-foot .btn-primary {
    flex: 2;
    min-height: 52px;
    font-size: var(--fs-md);
  }
</style>
