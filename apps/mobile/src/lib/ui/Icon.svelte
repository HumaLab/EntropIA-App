<!-- EntropIA icon set (I1, S10): the P7 «Archivo nocturno refinado» set.
  24x24 grid, 1.75 stroke, round caps/joins, no emojis or glyphs.
  The trash can is the redrawn one (lid + handle, trapezoid body, two
  slots), shared with the camera «delete last shot» control.
  Pre-I1 names stay valid as aliases (settings→gear, document→doc,
  photo→foto, interview→mic, export→exp, close→x, warning→warn,
  location→gps, bluetooth→bt, perspective→persp, rotate-left→rot-l,
  rotate-right→rot-r); new artboard ids (chev, up, down-arr, down,
  undo, recdot, home, recents, share, txt, move, minus, globe, shield,
  flatten, copy, edit, phone, vol …) render the same geometry.
  Filled glyphs (play/pause/stop/dots/recdot) carry their own fill.
  Usage: <Icon name="trash" /> — pass title="…" only when the icon alone
  conveys meaning (otherwise it is aria-hidden; label the control). -->
<script lang="ts">
  export type IconName =
    | "back"
    | "chev"
    | "up"
    | "down-arr"
    | "down"
    | "settings"
    | "gear"
    | "plus"
    | "minus"
    | "document"
    | "doc"
    | "photo"
    | "foto"
    | "interview"
    | "mic"
    | "export"
    | "exp"
    | "share"
    | "rotate-left"
    | "rot-l"
    | "rotate-right"
    | "rot-r"
    | "crop"
    | "perspective"
    | "persp"
    | "flatten"
    | "check"
    | "close"
    | "x"
    | "trash"
    | "undo"
    | "pause"
    | "play"
    | "stop"
    | "record"
    | "recdot"
    | "home"
    | "recents"
    | "dots"
    | "flag"
    | "location"
    | "gps"
    | "bluetooth"
    | "bt"
    | "warning"
    | "warn"
    | "info"
    | "txt"
    | "move"
    | "globe"
    | "shield"
    | "copy"
    | "edit"
    | "phone"
    | "vol";

  const back = '<path d="M14.5 5.5L8.5 12l6 6.5"/>';
  const gear =
    '<circle cx="12" cy="12" r="3.2"/><path d="M12 2.8v3M12 18.2v3M2.8 12h3M18.2 12h3M5.2 5.2l2.1 2.1M16.7 16.7l2.1 2.1M18.8 5.2l-2.1 2.1M7.3 16.7l-2.1 2.1"/>';
  const doc =
    '<path d="M6 3.5h7.5L18 8v12.5H6z"/><path d="M13.5 3.5V8H18M9 12.5h6M9 16h6"/>';
  const foto =
    '<rect x="3.5" y="6.5" width="17" height="13" rx="1.5"/><circle cx="12" cy="13" r="3.4"/><path d="M8.5 6.5l1.2-2h4.6l1.2 2"/>';
  const mic =
    '<rect x="9" y="2.8" width="6" height="11" rx="3"/><path d="M5.8 11.5a6.2 6.2 0 0 0 12.4 0M12 17.7v3.5"/>';
  const exp =
    '<path d="M12 14.5V3.5M7.5 7.5L12 3l4.5 4.5"/><path d="M4 13.5v7h16v-7"/>';
  const rotL =
    '<path d="M4.5 12a7.5 7.5 0 1 0 2.2-5.3"/><path d="M4.5 4v4.5H9"/>';
  const rotR =
    '<path d="M19.5 12a7.5 7.5 0 1 1-2.2-5.3"/><path d="M19.5 4v4.5H15"/>';
  const persp = '<path d="M5 6.5l14-2.5v16l-14-2.5z"/>';
  const x = '<path d="M6 6l12 12M18 6L6 18"/>';
  const trash =
    '<path d="M4.5 6.5h15M9.5 6.5V4.8a.8.8 0 0 1 .8-.8h3.4a.8.8 0 0 1 .8.8v1.7"/><path d="M6.8 6.5l.8 12.1a1.6 1.6 0 0 0 1.6 1.4h5.6a1.6 1.6 0 0 0 1.6-1.4l.8-12.1"/><path d="M10.2 10.2v6.3M13.8 10.2v6.3"/>';
  const record =
    '<circle cx="12" cy="12" r="5" fill="currentColor" stroke="none"/><circle cx="12" cy="12" r="8.75"/>';
  const dots =
    '<circle cx="5" cy="12" r="1.6" fill="currentColor" stroke="none"/><circle cx="12" cy="12" r="1.6" fill="currentColor" stroke="none"/><circle cx="19" cy="12" r="1.6" fill="currentColor" stroke="none"/>';
  const gps =
    '<path d="M12 21s-6.5-5.6-6.5-10.4a6.5 6.5 0 0 1 13 0C18.5 15.4 12 21 12 21z"/><circle cx="12" cy="10.5" r="2.3"/>';
  const bt = '<path d="M7.5 7.5l9 9-4.5 4V3.5l4.5 4-9 9"/>';
  const warn =
    '<path d="M12 3.5L21.5 20h-19z"/><path d="M12 9.5V14"/><circle cx="12" cy="16.8" r="1.1" fill="currentColor" stroke="none"/>';
  const paths: Record<IconName, string> = {
    back,
    chev: '<path d="M9.5 5.5L15.5 12l-6 6.5"/>',
    up: '<path d="M12 18.5V5.5M6.5 11L12 5.5 17.5 11"/>',
    "down-arr": '<path d="M12 5.5v13M6.5 13L12 18.5 17.5 13"/>',
    down: '<path d="M12 3.5V14.5M7.5 10.5L12 15l4.5-4.5"/><path d="M4 16.5v4h16v-4"/>',
    settings: gear,
    gear,
    plus: '<path d="M12 5v14M5 12h14"/>',
    minus: '<path d="M5 12h14"/>',
    document: doc,
    doc,
    photo: foto,
    foto,
    interview: mic,
    mic,
    export: exp,
    exp,
    share:
      '<circle cx="18" cy="5.5" r="2.5"/><circle cx="6" cy="12" r="2.5"/><circle cx="18" cy="18.5" r="2.5"/><path d="M8.3 10.8l7.4-4.1M8.3 13.2l7.4 4.1"/>',
    "rotate-left": rotL,
    "rot-l": rotL,
    "rotate-right": rotR,
    "rot-r": rotR,
    crop: '<path d="M6 2.5V16a2 2 0 0 0 2 2h13.5"/><path d="M2.5 6H16a2 2 0 0 1 2 2v13.5"/>',
    perspective: persp,
    persp,
    flatten:
      '<path d="M4 7c3 2.5 13 2.5 16 0M4 17h16M12 11v4M9.5 13.5L12 16l2.5-2.5"/>',
    check: '<path d="M4.5 12.5l5 5 10-11"/>',
    close: x,
    x,
    trash,
    undo: '<path d="M8.5 5.5L4.5 9.5l4 4"/><path d="M5 9.5h8a6 6 0 0 1 0 12h-2.5"/>',
    pause:
      '<rect x="7" y="5" width="3.6" height="14" rx="1" fill="currentColor" stroke="none"/><rect x="13.4" y="5" width="3.6" height="14" rx="1" fill="currentColor" stroke="none"/>',
    play: '<path d="M8 5.5v13l11-6.5z" fill="currentColor" stroke="none"/>',
    stop: '<rect x="6.5" y="6.5" width="11" height="11" rx="1.5" fill="currentColor" stroke="none"/>',
    record,
    recdot: '<circle cx="12" cy="12" r="5.5" fill="currentColor" stroke="none"/>',
    home: '<circle cx="12" cy="12" r="6.5"/>',
    recents: '<rect x="5.5" y="5.5" width="13" height="13" rx="2.5"/>',
    dots,
    flag: '<path d="M6 21.5V3.5"/><path d="M6 4.2h11.5l-2.6 3.6 2.6 3.7H6"/>',
    location: gps,
    gps,
    bluetooth: bt,
    bt,
    warning: warn,
    warn,
    info: '<circle cx="12" cy="12" r="8.5"/><path d="M12 11v5"/><circle cx="12" cy="7.8" r="1.1" fill="currentColor" stroke="none"/>',
    txt: '<rect x="5" y="4" width="14" height="16" rx="1.5"/><path d="M8.5 9.5h7M8.5 13h7M8.5 16.5h4.5"/>',
    move: '<path d="M12 3v18M3 12h18"/><path d="M12 3L9.5 5.5M12 3l2.5 2.5M12 21l-2.5-2.5M12 21l2.5-2.5M3 12l2.5-2.5M3 12l2.5 2.5M21 12l-2.5-2.5M21 12l-2.5 2.5"/>',
    globe:
      '<circle cx="12" cy="12" r="8.5"/><path d="M3.5 12h17M12 3.5c-4.5 4.5-4.5 12.5 0 17M12 3.5c4.5 4.5 4.5 12.5 0 17"/>',
    shield:
      '<path d="M12 3l7.5 3v6c0 4.5-3.2 7.3-7.5 9-4.3-1.7-7.5-4.5-7.5-9V6z"/><path d="M9 12l2.2 2.2L15.5 10"/>',
    copy: '<rect x="8.5" y="8.5" width="12" height="12" rx="2"/><path d="M5 15.5v-11a1 1 0 0 1 1-1h11"/>',
    edit: '<path d="M15.5 4.5l4 4L9 19H5v-4z"/>',
    phone:
      '<path d="M6.5 4.5h3l1.5 4-2 1.5a11 11 0 0 0 5 5l1.5-2 4 1.5v3a2 2 0 0 1-2 2C9.8 19.5 4.5 14.2 4.5 6.5a2 2 0 0 1 2-2z"/>',
    vol: '<path d="M4 9.5v5h3.5L12 18.5v-13L7.5 9.5H4z"/><path d="M15 9a4.5 4.5 0 0 1 0 6M17.5 6.5a8 8 0 0 1 0 11"/>',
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
  stroke-width="1.75"
  stroke-linecap="round"
  stroke-linejoin="round"
  aria-hidden={title ? undefined : "true"}
  role={title ? "img" : undefined}
>
  {#if title}<title>{title}</title>{/if}
  {@html paths[name]}
</svg>
