<!-- I2 modal bottom sheet (07 artboard `.sheet`): scrim backdrop,
  grab handle, drag-to-dismiss with pointer events, Escape/back closes,
  focus trap with focus restore, safe-area bottom padding, 82dvh max
  height. Usage:
  <BottomSheet open={menuOpen} label={s.moveToBatch} onClose={close}>
    …sheet content…
  </BottomSheet>
  System back while open fires `popstate` (the hash route pops): the
  sheet closes instead of stacking behind the next screen. -->
<script lang="ts">
  import type { Snippet } from "svelte";

  let {
    open,
    label,
    onClose,
    children,
  }: {
    open: boolean;
    label: string;
    onClose: () => void;
    children: Snippet;
  } = $props();

  let sheet = $state<HTMLElement | null>(null);
  let dragY = $state(0);
  let previouslyFocused = $state<HTMLElement | null>(null);

  let dragStartY: number | null = null;
  let dragPointerId: number | null = null;

  const DISMISS_DISTANCE_PX = 96;

  function focusables(): HTMLElement[] {
    if (!sheet) return [];
    const nodes = sheet.querySelectorAll<HTMLElement>(
      'button, [href], input, select, textarea, [tabindex]:not([tabindex="-1"])',
    );
    return [...nodes].filter(
      (node) => !node.hasAttribute("disabled") && node.tabIndex !== -1,
    );
  }

  function onSheetKeydown(event: KeyboardEvent): void {
    if (event.key === "Tab") {
      const items = focusables();
      if (items.length === 0) {
        event.preventDefault();
        sheet?.focus();
        return;
      }
      const first = items[0];
      const last = items[items.length - 1];
      if (event.shiftKey && document.activeElement === first) {
        event.preventDefault();
        last.focus();
      } else if (!event.shiftKey && document.activeElement === last) {
        event.preventDefault();
        first.focus();
      }
    }
  }

  $effect(() => {
    if (!open) return;
    previouslyFocused = (
      document.activeElement instanceof HTMLElement ? document.activeElement : null
    );
    // Focus the sheet (fallback: first control) so Tab never starts
    // behind the scrim and screen readers land inside the dialog.
    const first = focusables()[0];
    (first ?? sheet)?.focus();

    const onKey = (event: KeyboardEvent): void => {
      if (event.key === "Escape") {
        event.preventDefault();
        onClose();
      }
    };
    const onPopState = (): void => {
      onClose();
    };
    window.addEventListener("keydown", onKey);
    window.addEventListener("popstate", onPopState);
    return () => {
      window.removeEventListener("keydown", onKey);
      window.removeEventListener("popstate", onPopState);
      dragY = 0;
      dragStartY = null;
      dragPointerId = null;
      previouslyFocused?.focus();
      previouslyFocused = null;
    };
  });

  function onGrabPointerDown(event: PointerEvent): void {
    if (event.pointerType === "mouse" && event.button !== 0) return;
    dragStartY = event.clientY;
    dragPointerId = event.pointerId;
    (event.currentTarget as HTMLElement).setPointerCapture(event.pointerId);
  }

  function onGrabPointerMove(event: PointerEvent): void {
    if (dragStartY === null || event.pointerId !== dragPointerId) return;
    dragY = Math.max(0, event.clientY - dragStartY);
  }

  function onGrabPointerEnd(event: PointerEvent): void {
    if (dragStartY === null || event.pointerId !== dragPointerId) return;
    dragStartY = null;
    dragPointerId = null;
    if (dragY >= DISMISS_DISTANCE_PX) {
      dragY = 0;
      onClose();
    } else {
      dragY = 0;
    }
  }
</script>

{#if open}
  <!-- svelte-ignore a11y_click_events_have_key_events -->
  <!-- svelte-ignore a11y_no_static_element_interactions -->
  <div
    class="sheet-backdrop"
    onclick={() => onClose()}
    aria-hidden="true"
  ></div>
  <!-- The dialog landmark on a plain container is intentional:
    the sheet is a modal `role="dialog"`, not a document section. -->
  <!-- svelte-ignore a11y_no_noninteractive_element_to_interactive_role -->
  <section
    class="sheet-modal"
    role="dialog"
    aria-modal="true"
    aria-label={label}
    tabindex="-1"
    bind:this={sheet}
    onkeydown={onSheetKeydown}
    style:transform={dragY > 0 ? `translateY(${dragY}px)` : undefined}
  >
    <!-- The grab zone is the drag handle: pointer drag dismisses down
      96 px, Escape/scrim/back close, Tab stays trapped inside. -->
    <!-- The grab handle is pointer-only by design (drag to dismiss);
      keyboard users close with Escape, so the separator stays
      focusable without a key handler of its own. -->
    <!-- svelte-ignore a11y_no_noninteractive_tabindex -->
    <div
      class="sheet-grabzone"
      data-grab="true"
      onpointerdown={onGrabPointerDown}
      onpointermove={onGrabPointerMove}
      onpointerup={onGrabPointerEnd}
      onpointercancel={onGrabPointerEnd}
      role="separator"
      aria-label={label}
      aria-orientation="horizontal"
      tabindex="0"
    >
      <span class="sheet-grab" aria-hidden="true"></span>
    </div>
    {@render children()}
  </section>
{/if}
