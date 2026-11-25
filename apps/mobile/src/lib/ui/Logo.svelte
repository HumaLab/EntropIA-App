<!-- EntropIA geometric «e» mark (Archivo nocturno artboard). The real mark
  from apps/mobile/icon-source/entropia-logo.png: a solid LEFT half-disc
  (center 256,250, radius 210) plus a solid upper-right quarter-disc bowl
  (radius 117), minus a quarter-disc hole in the lower half (radius 110).
  Inline SVG so it follows currentColor; wrap it in .brand-mark for the
  soft circle. The mark is built around its circle center (256,250) — the
  vertical spine — so it is centered on that point, not on its bbox
  (x 46..373): bbox centering pushes the spine right of center. -->
<script lang="ts">
  let {
    size = 34,
    title = "",
  }: {
    size?: number;
    title?: string;
  } = $props();
</script>

<svg
  width={size}
  height={size}
  viewBox="0 0 512 512"
  fill="currentColor"
  aria-hidden={title ? undefined : "true"}
  role={title ? "img" : undefined}
>
  {#if title}<title>{title}</title>{/if}
  <g transform="translate(0 6)">
    <path
      d="M256 40 A210 210 0 0 0 256 460 L256 360 A110 110 0 0 1 146 250 L373 250 A117 117 0 0 0 256 133 Z"
    />
  </g>
</svg>
