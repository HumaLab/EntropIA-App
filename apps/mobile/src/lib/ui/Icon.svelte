<!-- Small inline-SVG icon set from the Archivo nocturno artboard (R1).
  24x24 stroke icons (currentColor); pause/play/stop/record glyphs are filled.
  Transport glyphs share one grid: pause bars (4 wide, 3 gap, centered on
  x=12), stop square (11x11 centered, r=2.5), play triangle (base x=9,
  apex x=19: the centroid sits just right of center so the triangle reads
  optically centered), record dot (r=5) in a ring (r=8.75).
  Usage: <Icon name="back" /> — pass title="…" only when the icon alone
  conveys meaning (otherwise it is aria-hidden; label the control). -->
<script lang="ts">
  export type IconName =
    | "back"
    | "settings"
    | "plus"
    | "document"
    | "photo"
    | "interview"
    | "export"
    | "rotate-left"
    | "rotate-right"
    | "crop"
    | "perspective"
    | "check"
    | "close"
    | "trash"
    | "pause"
    | "play"
    | "stop"
    | "record"
    | "dots"
    | "flag"
    | "location"
    | "bluetooth"
    | "warning"
    | "info"
    | "search";

  const paths: Record<IconName, string> = {
    back: '<path d="M15 5l-7 7 7 7"/>',
    settings:
      '<circle cx="12" cy="12" r="3.2"/><path d="M19 12a7 7 0 0 0-.1-1.2l2-1.5-2-3.4-2.3 1a7 7 0 0 0-2-1.2L14.2 3h-4l-.4 2.5a7 7 0 0 0-2 1.2l-2.3-1-2 3.4 2 1.5a7 7 0 0 0 0 2.4l-2 1.5 2 3.4 2.3-1a7 7 0 0 0 2 1.2l.4 2.5h4l.4-2.5a7 7 0 0 0 2-1.2l2.3 1 2-3.4-2-1.5c.06-.4.1-.8.1-1.2z"/>',
    plus: '<path d="M12 5v14M5 12h14"/>',
    document: '<path d="M6 3h8l4 4v14H6z"/><path d="M14 3v4h4M9 12h6M9 16h6"/>',
    photo:
      '<rect x="3" y="7" width="18" height="13" rx="2"/><circle cx="12" cy="13" r="3.5"/><path d="M8 7l1.5-2.5h5L16 7"/>',
    interview:
      '<rect x="9" y="3" width="6" height="11" rx="3"/><path d="M5 11a7 7 0 0 0 14 0M12 18v3"/>',
    export: '<path d="M12 15V4M7 8l5-5 5 5"/><path d="M5 12v8h14v-8"/>',
    "rotate-left": '<path d="M3 12a9 9 0 1 0 2.6-6.4"/><path d="M3 4v5h5"/>',
    "rotate-right": '<path d="M21 12a9 9 0 1 1-2.6-6.4"/><path d="M21 4v5h-5"/>',
    crop: '<path d="M6 2v16h16"/><path d="M2 6h16v16"/>',
    perspective: '<path d="M6 3h12l4 18H2z"/><path d="M6 3l4 5M18 3l-4 5"/>',
    check: '<path d="M4 12.5l5 5L20 6.5"/>',
    close: '<path d="M6 6l12 12M18 6L6 18"/>',
    trash:
      '<path d="M4 7h16M9 7V5h6v2M6 7l1 13h10l1-13"/><path d="M10 11v6M14 11v6"/>',
    pause:
      '<rect x="6.5" y="5.5" width="4" height="13" rx="1.6" fill="currentColor" stroke="none"/><rect x="13.5" y="5.5" width="4" height="13" rx="1.6" fill="currentColor" stroke="none"/>',
    play: '<path d="M9 6v12l10-6z" fill="currentColor" stroke="none"/>',
    stop: '<rect x="6.5" y="6.5" width="11" height="11" rx="2.5" fill="currentColor" stroke="none"/>',
    record:
      '<circle cx="12" cy="12" r="5" fill="currentColor" stroke="none"/><circle cx="12" cy="12" r="8.75"/>',
    dots: '<circle cx="12" cy="5" r="1.8" fill="currentColor" stroke="none"/><circle cx="12" cy="12" r="1.8" fill="currentColor" stroke="none"/><circle cx="12" cy="19" r="1.8" fill="currentColor" stroke="none"/>',
    flag: '<path d="M6.5 21V4"/><path d="M6.5 4.5h11l-2.75 3.75 2.75 3.75h-11"/>',
    location:
      '<path d="M12 21s7-6.1 7-11a7 7 0 1 0-14 0c0 4.9 7 11 7 11z"/><circle cx="12" cy="10" r="2.5"/>',
    bluetooth: '<path d="M6.5 7l11 10-5.5 4V3L17.5 7l-11 10"/>',
    warning:
      '<path d="M12 3l10 18H2z"/><path d="M12 10v5"/><circle cx="12" cy="17.5" r="1" fill="currentColor" stroke="none"/>',
    info: '<circle cx="12" cy="12" r="9"/><path d="M12 11v5"/><circle cx="12" cy="8" r="1" fill="currentColor" stroke="none"/>',
    search: '<circle cx="11" cy="11" r="6.5"/><path d="M16 16l4.5 4.5"/>',
  };

  let {
    name,
    size = 22,
    title = "",
  }: {
    name: IconName;
    size?: number;
    title?: string;
  } = $props();
</script>

<svg
  width={size}
  height={size}
  viewBox="0 0 24 24"
  fill="none"
  stroke="currentColor"
  stroke-width="1.8"
  stroke-linecap="round"
  stroke-linejoin="round"
  aria-hidden={title ? undefined : "true"}
  role={title ? "img" : undefined}
>
  {#if title}<title>{title}</title>{/if}
  {@html paths[name]}
</svg>
