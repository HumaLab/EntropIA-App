<!-- I2 state chip (07 artboard `.chip`): icon + text, never
  color-only (the text always renders; the icon is decorative
  reinforcement). Variants: ok / warn / acc / bad / neutral.
  Usage: <Chip variant="ok" icon="check" text={s.…} /> -->
<script lang="ts">
  import Icon, { type IconName } from "./Icon.svelte";

  let {
    variant = "neutral",
    icon,
    text,
  }: {
    variant?: "ok" | "warn" | "acc" | "bad" | "neutral";
    icon?: IconName;
    text: string;
  } = $props();
</script>

<span class="chip {variant}">
  {#if icon}
    <Icon name={icon} size={14} />
  {/if}
  {text}
</span>
