<!-- I2 interview/document player (07 artboard `.player`): purely
  presentational — no `<audio>` element, no playback state machine.
  The owner holds the real player and passes position/duration plus
  callbacks; time math lives in `player-math.ts` (unit-tested).
  Controls: play/pause (52 dp), seek slider with a 48 dp hit area,
  «Desde el inicio», −10 s / +10 s, mono range line. Usage:
  <Player playing={playing} positionMs={pos} durationMs={dur}
    onToggle={toggle} onSeek={(ms)=>seek(ms)} onBack={back10}
    onForward={fwd10} onRestart={restart} /> -->
<script lang="ts">
  import Icon from "./Icon.svelte";
  import {
    clampPlayerPosition,
    formatPlayerRange,
    fromSliderSeconds,
    toSliderSeconds,
  } from "../player-math";
  import { getLang, stringsFor, subscribeLang, type Lang } from "../i18n";

  let {
    playing,
    positionMs,
    durationMs,
    disabled = false,
    onToggle,
    onSeek,
    onBack,
    onForward,
    onRestart,
  }: {
    playing: boolean;
    positionMs: number;
    durationMs: number;
    disabled?: boolean;
    onToggle: () => void;
    onSeek: (positionMs: number) => void;
    onBack: () => void;
    onForward: () => void;
    onRestart: () => void;
  } = $props();

  let lang = $state<Lang>(getLang());

  $effect(() => subscribeLang(() => {
    lang = getLang();
  }));

  const s = $derived(stringsFor(lang));
  const safeDuration = $derived(
    typeof durationMs === "number" && Number.isFinite(durationMs)
      ? Math.max(0, durationMs)
      : 0,
  );
  const sliderMax = $derived(Math.max(1, toSliderSeconds(safeDuration)));
  const sliderValue = $derived(
    Math.min(sliderMax, toSliderSeconds(clampPlayerPosition(positionMs, safeDuration))),
  );
  const controlsDisabled = $derived(disabled || safeDuration <= 0);
</script>

<div class="player">
  <div class="player-trow">
    <button
      type="button"
      class="player-pbtn"
      aria-label={playing ? s.pause : s.play}
      aria-pressed={playing}
      disabled={controlsDisabled}
      onclick={onToggle}
    >
      <Icon name={playing ? "pause" : "play"} size={24} />
    </button>
    <input
      type="range"
      class="player-seek"
      min={0}
      max={sliderMax}
      step={1}
      value={sliderValue}
      aria-label={s.seekLabel}
      disabled={controlsDisabled}
      oninput={(event) => onSeek(fromSliderSeconds(Number(event.currentTarget.value), safeDuration))}
    />
  </div>
  <p class="mono player-time" role="status">
    {formatPlayerRange(positionMs, safeDuration, lang)}
  </p>
  <div class="player-jumps">
    <button type="button" class="btn btn-ghost" disabled={controlsDisabled} onclick={onRestart}>
      {s.fromStart}
    </button>
    <button type="button" class="btn btn-ghost" disabled={controlsDisabled} onclick={onBack}>
      {s.back10s}
    </button>
    <button type="button" class="btn btn-ghost" disabled={controlsDisabled} onclick={onForward}>
      {s.fwd10s}
    </button>
  </div>
</div>
