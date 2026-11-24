<script lang="ts">
  import { clampPan, clampScale, zoomByPinch } from "./photo-viewer-math";
  import Icon from "./ui/Icon.svelte";

  interface Props {
    src: string;
    alt: string;
    closeLabel: string;
    onClose: () => void;
    /** When set, the viewer offers an «Editar» action opening the full
        editor (the thumbnail rows carry no edit icon of their own). */
    editLabel?: string | null;
    onEdit?: (() => void) | null;
  }

  let { src, alt, closeLabel, onClose, editLabel = null, onEdit = null }: Props = $props();

  // CSS zoom/pan state; the image file is the ~2048 px native preview.
  let scale = $state(1);
  let pan = $state({ x: 0, y: 0 });
  let stage: HTMLDivElement | null = $state(null);
  let frame: HTMLImageElement | null = $state(null);
  let tracking = $state(false);
  let lastSingle: { x: number; y: number } | null = null;
  let pinchStart: { dist: number; scale: number } | null = null;
  let lastMid: { x: number; y: number } | null = null;
  let pushed = false;
  let dismissed = false;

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
    tracking = true;
    const touches = event.touches;
    if (touches.length === 1) {
      lastSingle = { x: touches[0].clientX, y: touches[0].clientY };
      pinchStart = null;
      lastMid = null;
    } else if (touches.length === 2) {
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
    const next = clampScale(scale * (event.deltaY < 0 ? 1.15 : 1 / 1.15));
    if (next !== scale) {
      event.preventDefault();
      settle(next, pan);
    }
  }

  function ondoubleclick(): void {
    settle(scale > 1 ? 1 : 2, pan);
  }

  function requestClose(): void {
    if (dismissed) return;
    dismissed = true;
    // When the viewer pushed a history entry, going back fires popstate,
    // which closes the viewer (Android back gesture). Otherwise close now.
    if (pushed) {
      history.back();
    } else {
      onClose();
    }
  }

  $effect(() => {
    const onKey = (event: KeyboardEvent): void => {
      if (event.key === "Escape") requestClose();
    };
    const onPop = (): void => {
      dismissed = true;
      onClose();
    };
    window.addEventListener("keydown", onKey);
    // A history entry so the Android back gesture dismisses the viewer.
    history.pushState({ viewer: true }, "");
    pushed = true;
    window.addEventListener("popstate", onPop);
    return () => {
      window.removeEventListener("keydown", onKey);
      window.removeEventListener("popstate", onPop);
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
  <img
    bind:this={frame}
    src={src}
    alt={alt}
    draggable="false"
    style={`transform: translate(${pan.x}px, ${pan.y}px) scale(${scale});`}
  />
  <button type="button" class="icon-btn viewer-close" onclick={requestClose} aria-label={closeLabel}>
    <Icon name="close" />
  </button>
  {#if editLabel && onEdit}
    {@const edit = onEdit}
    <div class="viewer-bar">
      <button type="button" class="btn btn-primary" onclick={() => edit()}>
        <Icon name="crop" size={20} />{editLabel}
      </button>
    </div>
  {/if}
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

  .viewer-close {
    position: absolute;
    top: calc(max(var(--sp-2), env(safe-area-inset-top, 0px)) + var(--sp-1));
    right: max(var(--sp-2), env(safe-area-inset-right, 0px));
    background: rgba(13, 16, 23, 0.8);
    border: 1px solid var(--hair);
    color: var(--text);
  }

  .viewer-close:hover:not(:disabled) {
    background: var(--elevated);
    color: var(--text);
  }

  /* Bottom action bar: thumb-reach «Editar», clear of the nav bar. */
  .viewer-bar {
    position: absolute;
    left: 0;
    right: 0;
    bottom: 0;
    display: flex;
    padding: var(--sp-3) var(--sp-5) calc(var(--sp-3) + env(safe-area-inset-bottom, 0px));
    background: linear-gradient(transparent, rgba(4, 5, 8, 0.9));
  }

  .viewer-bar .btn {
    flex: 1;
    min-height: 56px;
    font-size: var(--fs-md);
  }
</style>
