<script lang="ts">
  import { untrack } from "svelte";
  import { currentStrings } from "./i18n";
  import { parseEditFilter, type EditFilter } from "./image-edit";
  import type { EditOptions } from "./capture";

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
  }

  let { busy, onApply, onClose, showFilter = false, initialFilter = "original" }: Props = $props();
  const s = currentStrings();

  let quarterTurns = $state(0);
  let straighten = $state(0);
  let useCrop = $state(false);
  // The editor instance is recreated on every open, so the initial
  // filter is read once (untrack: later prop identity must not reset
  // the user's in-progress choice).
  let filter = $state<EditFilter>(untrack(() => parseEditFilter(initialFilter)));
  let cropX = $state(0);
  let cropY = $state(0);
  let cropW = $state(100);
  let cropH = $state(100);

  function clampPercent(value: number): number {
    if (Number.isNaN(value)) return 0;
    return Math.min(100, Math.max(0, value));
  }

  function submit(): void {
    const options: EditOptions = {
      rotationDegrees: quarterTurns * 90,
      straightenDegrees: Math.min(15, Math.max(-15, straighten || 0)),
      quality: 90,
    };
    if (showFilter) options.filter = filter;
    if (useCrop) {
      const x = clampPercent(cropX) / 100;
      const y = clampPercent(cropY) / 100;
      const w = clampPercent(cropW) / 100;
      const h = clampPercent(cropH) / 100;
      if (w > 0 && h > 0 && x + w <= 1.001 && y + h <= 1.001) {
        options.crop = { x, y, width: Math.min(w, 1 - x), height: Math.min(h, 1 - y) };
      }
    }
    onApply(options);
  }
</script>

<div class="editor">
  <div class="row">
    <button
      type="button"
      disabled={busy}
      onclick={() => {
        quarterTurns = (quarterTurns + 1) % 4;
      }}>{s.rotate90} ({quarterTurns * 90}°)</button
    >
    <button type="button" disabled={busy} onclick={() => (quarterTurns = 0)}>0°</button>
  </div>
  <label>
    {s.straighten}
    <input
      type="number"
      min="-15"
      max="15"
      step="0.5"
      bind:value={straighten}
      disabled={busy}
    />
  </label>
  <label class="check">
    <input type="checkbox" bind:checked={useCrop} disabled={busy} />
    {s.useCrop}
  </label>
  {#if useCrop}
    <div class="grid">
      <label>{s.cropX}<input type="number" min="0" max="100" bind:value={cropX} disabled={busy} /></label>
      <label>{s.cropY}<input type="number" min="0" max="100" bind:value={cropY} disabled={busy} /></label>
      <label>{s.cropW}<input type="number" min="1" max="100" bind:value={cropW} disabled={busy} /></label>
      <label>{s.cropH}<input type="number" min="1" max="100" bind:value={cropH} disabled={busy} /></label>
    </div>
  {/if}
  {#if showFilter}
    <fieldset>
      <legend>{s.filterLabel}</legend>
      <label class="check">
        <input type="radio" name="edit-filter" value="original" bind:group={filter} disabled={busy} />
        {s.filterOriginal}
      </label>
      <label class="check">
        <input type="radio" name="edit-filter" value="enhanced" bind:group={filter} disabled={busy} />
        {s.filterEnhanced}
      </label>
      <label class="check">
        <input type="radio" name="edit-filter" value="bw" bind:group={filter} disabled={busy} />
        {s.filterBw}
      </label>
    </fieldset>
  {/if}
  <div class="row">
    <button type="button" disabled={busy} onclick={submit}>{s.applyEdit}</button>
    <button type="button" disabled={busy} onclick={onClose}>{s.cancel}</button>
  </div>
</div>

<style>
  .editor {
    display: flex;
    flex-direction: column;
    gap: 0.5rem;
    border: 1px solid #ccc;
    padding: 0.5rem;
    margin-top: 0.5rem;
  }

  .row {
    display: flex;
    gap: 0.5rem;
    flex-wrap: wrap;
  }

  .grid {
    display: grid;
    grid-template-columns: 1fr 1fr;
    gap: 0.5rem;
  }

  label {
    display: flex;
    flex-direction: column;
    gap: 0.25rem;
  }

  .check {
    flex-direction: row;
    align-items: center;
  }

  fieldset {
    display: flex;
    gap: 0.5rem;
    flex-wrap: wrap;
    border: 1px solid #ccc;
    padding: 0.5rem;
    margin: 0;
  }

  fieldset label {
    flex-direction: row;
    align-items: center;
  }

  input {
    padding: 0.5rem;
    font-size: 1rem;
  }

  button {
    padding: 0.5rem 1rem;
    font-size: 1rem;
  }
</style>
