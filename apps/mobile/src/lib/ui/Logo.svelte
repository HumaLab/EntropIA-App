<!-- EntropIA geometric «e» mark (Archivo nocturno artboard). Inline SVG so it
  follows currentColor; wrap it in .brand-mark for the soft circle. -->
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
  viewBox="0 0 32 32"
  fill="currentColor"
  aria-hidden={title ? undefined : "true"}
  role={title ? "img" : undefined}
>
  {#if title}<title>{title}</title>{/if}
  <path
    d="M27 17.5H10.4c.6 4.7 3.9 7.4 8.4 7.4 2.9 0 5.3-1.1 6.9-2.9l2.5 2.2c-2.2 2.5-5.5 3.9-9.4 3.9C11.3 28.1 6 23 6 16.4 6 10 11.2 4.9 17.6 4.9c6 0 10.4 4.4 10.4 11l-.2 1.6zm-16.5-3h13.2c-.4-3.6-2.7-6.1-6.1-6.1-3.3 0-6 2.3-7.1 6.1z"
  />
</svg>
