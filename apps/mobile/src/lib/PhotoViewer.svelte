<!-- I4 S12 (07 `s-visor`): `−`/`100 %`/`+` step the zoom ±50 % (clamped
  to the viewer range by `stepZoom`), the tag reads the live `%`, and
  a double-tap toggles 100 % <-> 200 % (`toggleDoubleTapZoom`).
  `Anterior`/`Siguiente` replace the edge arrows so every control is a
  labelled ≥48 dp button; swipe and keyboard navigation stay. -->
<script lang="ts">
  import { classifySwipe } from "./swipe-nav";
  import { MAX_ZOOM, MIN_ZOOM, clampPan, clampScale, formatZoomPercent, stepZoom, toggleDoubleTapZoom, zoomByPinch } from "./photo-viewer-math";
  import { isViewerControlTarget, viewerGesturesEnabled } from "./photo-viewer-nav";
  import { OverlayController, isViewerState } from "./overlay-history";
  import Icon from "./ui/Icon.svelte";

  interface Props {
    /** Target photo preview; `null` while it loads (viewer shows the
        loading state, never the previous photo). */
    src: string | null;
    alt: string;
    closeLabel: string;
    /** Loading text for the navigation gap; falls back to a bare
        status region when omitted (older callers). */
    loadingLabel?: string | null;
    onClose: () => void;
    /** When set, the viewer offers an «Editar» action opening the full
        editor (the thumbnail rows carry no edit icon of their own). */
    editLabel?: string | null;
    onEdit?: (() => void) | null;
    /**
     * Swipe/arrow navigation to the previous/next photo of the batch
     * (or page of the document). The caller owns neighbor resolution
     * and the autosave flush; the viewer only classifies the gesture.
     * Labels come from the caller (photo vs page wording).
     */
    onPrev?: (() => void) | null;
    onNext?: (() => void) | null;
    hasPrev?: boolean;
    hasNext?: boolean;
    prevLabel?: string | null;
    nextLabel?: string | null;
    /** I4 S12 (07 `s-visor`): labelled zoom controls (−/100 %/+). */
    zoomInLabel?: string | null;
    zoomOutLabel?: string | null;
    zoomResetLabel?: string | null;
  }

  let { src, alt, closeLabel, loadingLabel = null, onClose, editLabel = null, onEdit = null, onPrev = null, onNext = null, hasPrev = false, hasNext = false, prevLabel = null, nextLabel = null, zoomInLabel = null, zoomOutLabel = null, zoomResetLabel = null }: Props = $props();

  // CSS zoom/pan state; the image file is the ~2048 px native preview.
  let scale = $state(1);
  let pan = $state({ x: 0, y: 0 });
  let stage: HTMLDivElement | null = $state(null);
  let frame: HTMLImageElement | null = $state(null);
  let tracking = $state(false);
  let lastSingle: { x: number; y: number } | null = null;
  let pinchStart: { dist: number; scale: number } | null = null;
  let lastMid: { x: number; y: number } | null = null;
  let overlay: OverlayController | null = null;
  /** Swipe start of the current single-finger gesture (null for pinches). */
  let swipeStart: { x: number; y: number } | null = null;

  function baseSize(): { width: number; height: number } {
    return {
      width: frame?.clientWidth ?? stage?.clientWidth ?? 1,
      height: frame?.clientHeight ?? stage?.clientHeight ?? 1,
    };
  }

  function viewSize(): { width: number; height: number } {
    return {
      width: stage?.clientWidth ?? 1,
      height: stage?.clientHeight ?? 1,
    };
  }

  function settle(nextScale: number, nextPan: { x: number; y: number }): void {
    scale = clampScale(nextScale);
    pan = scale === 1 ? { x: 0, y: 0 } : clampPan(nextPan, baseSize(), viewSize(), scale);
  }

  function pinchDist(a: Touch, b: Touch): number {
    return Math.hypot(a.clientX - b.clientX, a.clientY - b.clientY);
  }

  function ontouchstart(event: TouchEvent): void {
    // Taps on the arrows/close/edit are button presses, not gestures.
    if (isViewerControlTarget(event.target)) {
      tracking = false;
      swipeStart = null;
      return;
    }
    tracking = true;
    const touches = event.touches;
    if (touches.length === 1) {
      lastSingle = { x: touches[0].clientX, y: touches[0].clientY };
      swipeStart = { x: touches[0].clientX, y: touches[0].clientY };
      pinchStart = null;
      lastMid = null;
    } else if (touches.length === 2) {
      swipeStart = null;
      pinchStart = { dist: Math.max(1, pinchDist(touches[0], touches[1])), scale };
      lastMid = {
        x: (touches[0].clientX + touches[1].clientX) / 2,
        y: (touches[0].clientY + touches[1].clientY) / 2,
      };
      lastSingle = null;
    }
  }

  function ontouchmove(event: TouchEvent): void {
    if (!tracking) return;
    // Loading gap (`src` null): no frame exists, so pan/pinch must
    // no-op instead of settling a transform over a missing image.
    // Swipe navigation still runs on touchend below.
    if (!viewerGesturesEnabled(src)) return;
    // Keep the page from scrolling while zooming or panning the photo.
    if (event.cancelable) event.preventDefault();
    const touches = event.touches;
    if (touches.length === 1 && lastSingle && pinchStart === null) {
      const dx = touches[0].clientX - lastSingle.x;
      const dy = touches[0].clientY - lastSingle.y;
      lastSingle = { x: touches[0].clientX, y: touches[0].clientY };
      if (scale > 1) settle(scale, { x: pan.x + dx, y: pan.y + dy });
    } else if (touches.length === 2 && pinchStart && lastMid) {
      const dist = Math.max(1, pinchDist(touches[0], touches[1]));
      const mid = {
        x: (touches[0].clientX + touches[1].clientX) / 2,
        y: (touches[0].clientY + touches[1].clientY) / 2,
      };
      const next = zoomByPinch(pinchStart.scale, dist / pinchStart.dist);
      settle(next, { x: pan.x + (mid.x - lastMid.x), y: pan.y + (mid.y - lastMid.y) });
      lastMid = mid;
    }
  }

  function ontouchend(event: TouchEvent): void {
    // Taps toggle the zoom 100 % <-> 200 % on double-tap (07 `s-visor`,
    // at any zoom); swipes navigate only at rest zoom, and pinches
    // never navigate (swipeStart cleared above).
    const end = event.changedTouches[0];
    if (swipeStart && end && event.touches.length === 0) {
      const dx = end.clientX - swipeStart.x;
      const dy = end.clientY - swipeStart.y;
      if (Math.abs(dx) < 12 && Math.abs(dy) < 12) {
        const now = Date.now();
        if (now - lastTapAt < 340) {
          if (viewerGesturesEnabled(src)) settle(toggleDoubleTapZoom(scale), pan);
          lastTapAt = 0;
        } else {
          lastTapAt = now;
        }
      } else if (scale === 1) {
        const direction = classifySwipe({
          dx,
          dy,
          width: stage?.clientWidth ?? 0,
        });
        if (direction === -1 && hasPrev) onPrev?.();
        else if (direction === 1 && hasNext) onNext?.();
      }
    }
    swipeStart = null;
    if (event.touches.length === 0) {
      tracking = false;
      lastSingle = null;
      pinchStart = null;
      lastMid = null;
    } else if (event.touches.length === 1) {
      lastSingle = { x: event.touches[0].clientX, y: event.touches[0].clientY };
      pinchStart = null;
      lastMid = null;
    }
  }

  function onwheel(event: WheelEvent): void {
    if (!viewerGesturesEnabled(src)) return;
    const next = clampScale(scale * (event.deltaY < 0 ? 1.15 : 1 / 1.15));
    if (next !== scale) {
      event.preventDefault();
      settle(next, pan);
    }
  }

  function ondoubleclick(event: MouseEvent): void {
    // Two quick control taps must not toggle zoom.
    if (isViewerControlTarget(event.target)) return;
    if (!viewerGesturesEnabled(src)) return;
    settle(toggleDoubleTapZoom(scale), pan);
  }

  /** I4 S12 (07 `s-visor`): −/+ step ±50 %, the middle resets 100 %. */
  function zoomStep(direction: 1 | -1): void {
    if (!viewerGesturesEnabled(src)) return;
    settle(stepZoom(scale, direction), pan);
  }

  function zoomReset(): void {
    settle(1, pan);
  }

  /** Last single-tap timestamp for the touch double-tap rule. */
  let lastTapAt = $state(0);

  function requestClose(): void {
    // The shared overlay controller pops our entry (Android back and
    // the close button behave alike) and closes exactly once; the
    // handoff to the editor unmounts without popping so the editor
    // can replace our entry instead of stacking a stale one.
    if (overlay !== null) {
      void overlay.requestClose();
      return;
    }
    onClose();
  }

  $effect(() => {
    // Sibling navigation swaps the source: reset zoom/pan instead of
    // keeping a stale transform over the new photo/page.
    void src;
    scale = 1;
    pan = { x: 0, y: 0 };
  });

  $effect(() => {
    const onKey = (event: KeyboardEvent): void => {
      if (event.key === "Escape") requestClose();
      else if (event.key === "ArrowLeft" && hasPrev) onPrev?.();
      else if (event.key === "ArrowRight" && hasNext) onNext?.();
    };
    const history = window.history;
    const controller = new OverlayController(
      {
        pushState: (state: unknown, title: string, url?: string): void => {
          history.pushState(state, title, url);
        },
        replaceState: (state: unknown, title: string, url?: string): void => {
          history.replaceState(state, title, url);
        },
        back: (): void => {
          history.back();
        },
        peekState: (): unknown => history.state,
      },
      {
        marker: { viewer: true },
        isOwnState: isViewerState,
        onClose: () => onClose(),
        // The viewer holds no pending work: back closes immediately.
        drain: () => Promise.resolve(true),
      },
    );
    overlay = controller;
    controller.mount();
    const onPop = (): void => {
      void controller.handlePopstate();
    };
    window.addEventListener("keydown", onKey);
    window.addEventListener("popstate", onPop);
    return () => {
      window.removeEventListener("keydown", onKey);
      window.removeEventListener("popstate", onPop);
      if (overlay === controller) overlay = null;
    };
  });
</script>

<div
  class="viewer"
  role="dialog"
  aria-modal="true"
  aria-label={alt}
  tabindex={-1}
  bind:this={stage}
  ontouchstart={ontouchstart}
  ontouchmove={ontouchmove}
  ontouchend={ontouchend}
  ontouchcancel={ontouchend}
  onwheel={onwheel}
  ondblclick={ondoubleclick}
>
  {#if src}
    <img
      bind:this={frame}
      src={src}
      alt={alt}
      draggable="false"
      style={`transform: translate(${pan.x}px, ${pan.y}px) scale(${scale});`}
    />
  {:else}
    <p class="viewer-loading" role="status">{loadingLabel ?? ""}</p>
  {/if}
  <button type="button" class="icon-btn viewer-close" onclick={requestClose} aria-label={closeLabel}>
    <Icon name="close" />
  </button>
  <!-- I4 S12 (07 `s-visor`): the live zoom tag over the image. -->
  <span class="zoomtag" role="status" aria-live="polite">{formatZoomPercent(scale)}</span>
  <div class="viewer-bar">
    <div class="viewer-navrow" role="group" aria-label={alt}>
      <button
        type="button"
        class="btn btn-ghost"
        onclick={() => onPrev?.()}
        disabled={!hasPrev || !onPrev}
        aria-label={prevLabel}
      >
        <Icon name="back" size={18} />{prevLabel}
      </button>
      <button
        type="button"
        class="btn btn-ghost"
        onclick={() => onNext?.()}
        disabled={!hasNext || !onNext}
        aria-label={nextLabel}
      >
        {nextLabel}<Icon name="back" size={18} />
      </button>
    </div>
    <div class="viewer-zoomrow" role="group" aria-label={formatZoomPercent(scale)}>
      <button
        type="button"
        class="btn btn-ghost"
        onclick={() => zoomStep(-1)}
        disabled={scale <= MIN_ZOOM}
        aria-label={zoomOutLabel}
      >
        <Icon name="minus" size={20} />
      </button>
      <button
        type="button"
        class="btn btn-secondary"
        onclick={zoomReset}
        aria-label={zoomResetLabel}
      >
        {zoomResetLabel}
      </button>
      <button
        type="button"
        class="btn btn-ghost"
        onclick={() => zoomStep(1)}
        disabled={scale >= MAX_ZOOM}
        aria-label={zoomInLabel}
      >
        <Icon name="plus" size={20} />
      </button>
    </div>
    {#if editLabel && onEdit}
      {@const edit = onEdit}
      <button type="button" class="btn btn-primary" onclick={() => edit()}>
        <Icon name="crop" size={20} />{editLabel}
      </button>
    {/if}
  </div>
</div>

<style>
  .viewer {
    position: fixed;
    inset: 0;
    z-index: 50;
    display: flex;
    align-items: center;
    justify-content: center;
    background: rgba(4, 5, 8, 0.96);
    touch-action: none;
  }

  .viewer img {
    max-width: 100%;
    max-height: 100%;
    object-fit: contain;
    transform-origin: center;
    user-select: none;
    -webkit-user-select: none;
  }

  .viewer-loading {
    color: var(--text);
    padding: var(--sp-3);
  }

  .viewer-close {
    position: absolute;
    top: calc(max(var(--sp-2), env(safe-area-inset-top, 0px)) + var(--sp-1));
    right: max(var(--sp-2), env(safe-area-inset-right, 0px));
    background: rgba(13, 16, 23, 0.8);
    border: 1px solid var(--hair);
    /* I4 S12: the scrim stays near-black in both themes, so the close
       button uses fixed light ink (theme `--text` is dark-on-dark in
       light mode). */
    color: #eef1f7;
  }

  .viewer-close:hover:not(:disabled) {
    background: var(--elevated);
    color: #eef1f7;
  }

  /* I4 S12 (07 `s-visor` `.zoomtag`): live zoom over the image, always
     ≥12 px on a translucent pill. */
  .zoomtag {
    position: absolute;
    left: max(var(--sp-2), env(safe-area-inset-left, 0px));
    bottom: calc(var(--touch-min) * 3 + var(--sp-6) + env(safe-area-inset-bottom, 0px));
    font-size: var(--fs-xs);
    font-variant-numeric: tabular-nums;
    background: rgba(7, 8, 12, 0.88);
    color: #eef1f7;
    border: 1px solid rgba(255, 255, 255, 0.18);
    border-radius: 6px;
    padding: 5px 10px;
    pointer-events: none;
  }

  /* Bottom control column (07 `s-visor` btnrows): Anterior/Siguiente,
     −/100 %/+, then thumb-reach «Editar» — clear of the nav bar. */
  .viewer-bar {
    position: absolute;
    left: 0;
    right: 0;
    bottom: 0;
    display: flex;
    flex-direction: column;
    gap: var(--sp-2);
    padding: var(--sp-3) var(--sp-5) calc(var(--sp-3) + env(safe-area-inset-bottom, 0px));
    background: linear-gradient(transparent, rgba(4, 5, 8, 0.9));
  }

  .viewer-navrow,
  .viewer-zoomrow {
    display: flex;
    gap: var(--sp-2);
  }

  .viewer-bar .btn {
    flex: 1;
    min-width: 0;
    min-height: var(--touch-min);
    font-size: var(--fs-md);
  }

  /* The next chevron reuses the row pattern (back icon rotated 180°). */
  .viewer-navrow .btn:last-child > :global(svg) {
    transform: rotate(180deg);
  }

  /* I4 S12: ghost controls on the near-black scrim use fixed light
     ink + border in both themes (theme tokens go dark-on-dark in
     light mode). Disabled stays dim but legible. */
  .viewer-bar .btn-ghost {
    color: #eef1f7;
    border-color: rgba(255, 255, 255, 0.28);
  }

  .viewer-bar .btn-ghost:disabled {
    opacity: 0.45;
  }
</style>
