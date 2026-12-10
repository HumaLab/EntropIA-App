<!-- I2 tabs (07 artboard `.tabs`): `role="tablist"` with roving
  tabindex, ArrowLeft/ArrowRight/Home/End, every tab ≥48 dp. Panels
  live with the consumer: each tab points at `<id>-panel` and carries
  `tab-<id>`, so the panel renders
  `<section id="{active}-panel" role="tabpanel" aria-labelledby="tab-{active}" tabindex="0">`.
  Usage:
  <Tabs tabs={[{id:"contenido",label:s.…}]} active={tab} label={s.…} onSelect={(id)=>tab=id} /> -->
<script lang="ts">
  export interface TabItem {
    id: string;
    label: string;
  }

  let {
    tabs,
    active,
    label,
    onSelect,
  }: {
    tabs: TabItem[];
    active: string;
    label: string;
    onSelect: (id: string) => void;
  } = $props();

  let buttons: Array<HTMLButtonElement | null> = $state([]);

  function onTabKeydown(event: KeyboardEvent, index: number): void {
    let next: number | null = null;
    if (event.key === "ArrowRight") next = (index + 1) % tabs.length;
    else if (event.key === "ArrowLeft") next = (index - 1 + tabs.length) % tabs.length;
    else if (event.key === "Home") next = 0;
    else if (event.key === "End") next = tabs.length - 1;
    if (next === null) return;
    event.preventDefault();
    buttons[next]?.focus();
    onSelect(tabs[next].id);
  }
</script>

<div class="tabs" role="tablist" aria-label={label}>
  {#each tabs as tab, i (tab.id)}
    <button
      type="button"
      role="tab"
      id={`tab-${tab.id}`}
      aria-selected={active === tab.id}
      aria-controls={`${tab.id}-panel`}
      tabindex={active === tab.id ? 0 : -1}
      bind:this={buttons[i]}
      onclick={() => onSelect(tab.id)}
      onkeydown={(event) => onTabKeydown(event, i)}
    >
      {tab.label}
    </button>
  {/each}
</div>
