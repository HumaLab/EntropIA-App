<!-- I3 (07 artboard `.capturebar`): fixed bottom capture bar for the
  batch detail — Documento / Foto / Entrevista plus «Exportar este lote».
  Flex footer (never a floating overlay): the batch page reserves its
  height in normal flow, so list content never slides behind it, and the
  safe-area inset pads the system nav bar. Usage:
  <BottomCaptureBar docLabel={s.newDocument} … disabled={itemBusy}
    onDocument={…} onPhoto={…} onInterview={…}
    exportLabel={s.exportBatch} onExport={…} /> -->
<script lang="ts">
  import Icon from "./Icon.svelte";

  let {
    docLabel,
    docSub,
    photoLabel,
    photoSub,
    interviewLabel,
    interviewSub,
    exportLabel,
    disabled = false,
    onDocument,
    onPhoto,
    onInterview,
    onExport,
  }: {
    docLabel: string;
    docSub: string;
    photoLabel: string;
    photoSub: string;
    interviewLabel: string;
    interviewSub: string;
    exportLabel: string;
    disabled?: boolean;
    onDocument: () => void;
    onPhoto: () => void;
    onInterview: () => void;
    onExport: () => void;
  } = $props();
</script>

<footer class="capturebar">
  <div class="capgrid">
    <button type="button" class="capbtn" onclick={onDocument} {disabled}>
      <Icon name="document" />{docLabel}<small>{docSub}</small>
    </button>
    <button type="button" class="capbtn" onclick={onPhoto} {disabled}>
      <Icon name="photo" />{photoLabel}<small>{photoSub}</small>
    </button>
    <button type="button" class="capbtn" onclick={onInterview} {disabled}>
      <Icon name="interview" />{interviewLabel}<small>{interviewSub}</small>
    </button>
  </div>
  <button
    type="button"
    class="btn btn-primary block"
    onclick={onExport}
    {disabled}
  >
    <Icon name="export" />{exportLabel}
  </button>
</footer>
