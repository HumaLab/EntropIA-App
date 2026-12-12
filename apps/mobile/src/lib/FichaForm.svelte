<script lang="ts">
  import { currentStrings, getLang } from "./i18n";
  import { friendlyBackendError } from "./errors";
  import Icon from "./ui/Icon.svelte";
  import {
    FICHA_FIELDS,
    applyFichaDefaults,
    normalizeFicha,
    parseProvisionalFields,
    resolveClearProvisional,
    validateFicha,
    type FichaInput,
    type ItemType,
  } from "./ficha";
  import {
    areParticipantsDirty,
    isDraftDirty,
    mergeTouchedIntoStored,
    shouldResetDraft,
  } from "./ficha-draft";
  import { validateParticipants, type ParticipantRow } from "./interview";
  import { getSetting, updateFicha, type ItemDetail } from "./store";

  interface Props {
    item: ItemDetail;
    itemType: ItemType;
    onSaved: (detail: ItemDetail) => void;
    /** Section heading; defaults to the ficha title. Interview screens
        pass their pre/final heading so the ficha renders once, flat. */
    heading?: string;
  }

  let { item, itemType, onSaved, heading }: Props = $props();
  const s = currentStrings();
  const title = $derived(heading ?? s.fichaTitle);

  const FIELD_LABEL: Record<string, string> = {
    title: s.fieldTitle,
    description: s.fieldDescription,
    date: s.fieldDate,
    creator: s.fieldCreator,
    coverage: s.fieldCoverage,
    language: s.fieldLanguage,
    source: s.fieldSource,
    subject: s.fieldSubject,
    rights: s.fieldRights,
  };

  function initialValues(): Record<string, string> {
    const metadata =
      typeof item.metadata === "object" && item.metadata !== null
        ? (item.metadata as Record<string, unknown>)
        : {};
    const out: Record<string, string> = {};
    for (const field of FICHA_FIELDS[itemType]) {
      const raw = metadata[field];
      if (field === "subject") {
        out.subject = Array.isArray(raw) ? raw.join("; ") : typeof raw === "string" ? raw : "";
      } else {
        out[field] = typeof raw === "string" ? raw : "";
      }
    }
    return out;
  }

  /** Participant rows for interviews (names allow pseudonyms). */
  function initialParticipants(): ParticipantRow[] {
    if (!Array.isArray(item.participants)) return [];
    return (item.participants as unknown[])
      .filter(
        (entry): entry is { name: unknown; role: unknown } =>
          typeof entry === "object" && entry !== null,
      )
      .map((entry) => ({
        name: typeof entry.name === "string" ? entry.name : "",
        role: entry.role === "interviewee" ? "interviewee" : "interviewer",
      }));
  }

  let values = $state<Record<string, string>>(initialValues());
  let participants = $state<ParticipantRow[]>(initialParticipants());
  // T15 P1 baseline: what the draft opened with. A revision-only
  // refresh (auto-correct files bump the revision) must not wipe a
  // dirty draft; the save later overlays only touched fields onto the
  // fresh stored metadata. Plain snapshots (never shared refs:
  // `bind:value` mutates `values` in place); the refresh effect below
  // takes the first snapshot, so no reactive state is read here.
  let baselineValues: Record<string, string> | null = null;
  let baselineParticipants: ParticipantRow[] | null = null;
  let baselineId: string | null = null;
  let saving = $state(false);
  let error = $state<string | null>(null);
  let saved = $state(false);
  // R6 S6c capture-sourced fields pending review (date/place on
  // documents and photos); `confirmed` stages «Confirmar» taps.
  const marked: string[] = $derived(parseProvisionalFields(item.provisionalFields));
  let confirmed = $state<string[]>([]);

  // Refresh when the item changes: always on an item switch, otherwise
  // only when the form is clean. A dirty draft survives a revision-only
  // refresh (auto-correct files) so typing is never discarded; the save
  // merges only touched fields onto the fresh stored metadata.
  $effect(() => {
    const nextId = item.id;
    void item.revision;
    const snapValues = baselineValues;
    const snapParts = baselineParticipants;
    const snapId = baselineId;
    if (snapValues !== null && snapParts !== null && snapId !== null) {
      const dirty = isDraftDirty(
        snapValues,
        values,
        snapParts,
        participants,
        confirmed,
      );
      if (!shouldResetDraft(snapId, nextId, dirty)) return;
    }
    const freshValues = initialValues();
    const freshParticipants = initialParticipants();
    values = freshValues;
    participants = freshParticipants;
    baselineValues = { ...freshValues };
    baselineParticipants = freshParticipants.map((row) => ({ ...row }));
    baselineId = nextId;
    confirmed = [];
  });

  function errorMessage(keys: string[]): string {
    if (keys.includes("titleMissing")) return s.fichaTitleMissing;
    if (keys.includes("fieldNotForType")) return s.fichaNotForType;
    if (keys.includes("tooManySubjects")) return s.tooManySubjects;
    return s.fichaTooLong;
  }

  /** «Confirmar» on a marked field: keep the value, clear the mark. */
  async function confirmField(field: string): Promise<void> {
    if (!marked.includes(field) || confirmed.includes(field)) return;
    confirmed = [...confirmed, field];
    await submitSave();
  }

  function participantErrorMessage(keys: string[]): string | null {
    if (keys.includes("participantNameMissing")) return s.participantNameMissing;
    if (keys.includes("participantNameTooLong")) return s.participantNameTooLong;
    if (keys.includes("participantRoleInvalid")) return s.participantRoleInvalid;
    return null;
  }

  async function submitSave(): Promise<void> {
    if (saving) return;
    saving = true;
    error = null;
    saved = false;
    try {
      let defaults: FichaInput = {};
      try {
        const raw = await getSetting("ficha.defaults");
        if (raw) defaults = JSON.parse(raw) as FichaInput;
      } catch {
        defaults = {};
      }
      // Overlay only touched fields onto the FRESH stored metadata:
      // a newer stored field the user never touched survives the save.
      const storedMetadata =
        typeof item.metadata === "object" && item.metadata !== null
          ? (item.metadata as Record<string, unknown>)
          : {};
      const overlay = mergeTouchedIntoStored(
        storedMetadata,
        baselineValues ?? {},
        { ...values },
      );
      const merged = applyFichaDefaults(overlay, defaults, itemType);
      const problems = validateFicha(merged as FichaInput, itemType);
      if (problems.length > 0) {
        error = errorMessage(problems);
        return;
      }
      let participantsJson: string | undefined;
      if (itemType === "interview") {
        // Untouched participants are omitted so a newer stored list
        // survives; only a touched list is sent (whole-list replace).
        if (areParticipantsDirty(baselineParticipants ?? [], participants)) {
          const rows = participants.map((row) => ({
            name: row.name.trim(),
            role: row.role,
          }));
          const participantProblems = validateParticipants(rows);
          if (participantProblems.length > 0) {
            error = participantErrorMessage(participantProblems) ?? s.fichaTooLong;
            return;
          }
          participantsJson = JSON.stringify(rows);
        }
      }
      const { metadata } = normalizeFicha(merged, itemType);
      // Editing a marked field clears its mark; «Confirmar» without
      // editing stages the field explicitly. The store also clears on
      // value change, so the mark cannot survive a forgotten confirm.
      const clearList = resolveClearProvisional(initialValues(), { ...values }, marked, confirmed);
      const detail = await updateFicha(
        item.id,
        JSON.stringify(metadata),
        participantsJson,
        clearList,
      );
      // The draft now matches what is stored: re-baseline so the next
      // revision-only refresh still resets cleanly and the next save
      // diffs only newer touches.
      baselineValues = { ...values };
      baselineParticipants = participants.map((row) => ({ ...row }));
      confirmed = [];
      saved = true;
      onSaved(detail);
    } catch (failure) {
      error = friendlyBackendError(failure, getLang());
    } finally {
      saving = false;
    }
  }
</script>

<section class="ficha" aria-label={title}>
  <h3 class="eyebrow">{title}</h3>
  {#if itemType === "interview"}
    <div class="pgroup" role="group" aria-label={s.participants}>
      <h4 class="group-title">{s.participants}</h4>
      {#each participants as row, index (index)}
        <div class="participant">
          <div class="field participant-name">
            <label class="field-label" for={`participant-name-${index}`}>{s.participantName}</label>
            <input
              id={`participant-name-${index}`}
              type="text"
              bind:value={row.name}
              disabled={saving}
            />
          </div>
          <div class="field participant-role">
            <label class="field-label" for={`participant-role-${index}`}>{s.participantRole}</label>
            <select id={`participant-role-${index}`} bind:value={row.role} disabled={saving}>
              <option value="interviewer">{s.interviewerRole}</option>
              <option value="interviewee">{s.intervieweeRole}</option>
            </select>
          </div>
          <button
            type="button"
            class="icon-btn remove-btn"
            onclick={() => {
              participants = participants.filter((_, i) => i !== index);
            }}
            disabled={saving}
            aria-label={s.removeParticipant}
          >
            <Icon name="close" />
          </button>
        </div>
      {/each}
      <button
        type="button"
        class="btn btn-ghost add-btn"
        onclick={() => {
          participants = [...participants, { name: "", role: "interviewee" }];
        }}
        disabled={saving}
      >
        <Icon name="plus" size={20} />{s.addParticipant}
      </button>
    </div>
  {/if}
  {#each FICHA_FIELDS[itemType] as field (field)}
    <div class="field">
      <label class="field-label" for={`ficha-${item.id}-${field}`}>{FIELD_LABEL[field]}</label>
      {#if (field === "date" || field === "coverage") && marked.includes(field) && !confirmed.includes(field)}
        <span class="mark-row">
          <span class="chip chip-warn"><Icon name="info" size={12} />{s.provisionalChip}</span>
          <button
            type="button"
            class="btn confirm-btn"
            onclick={() => void confirmField(field)}
            disabled={saving}
          >
            <Icon name="check" size={12} />{s.confirmField}
          </button>
        </span>
      {/if}
      {#if field === "description" || field === "rights"}
        <textarea id={`ficha-${item.id}-${field}`} bind:value={values[field]} rows="3" disabled={saving}></textarea>
      {:else}
        <input id={`ficha-${item.id}-${field}`} type="text" bind:value={values[field]} disabled={saving} />
      {/if}
    </div>
  {/each}
  <button
    type="button"
    class="btn btn-primary save-btn"
    onclick={() => void submitSave()}
    disabled={saving}
  >
    {s.saveFicha}
  </button>
  {#if error}
    <div class="banner banner-danger" role="alert">
      <Icon name="warning" size={18} /><span>{error}</span>
    </div>
  {/if}
  {#if saved}
    <div class="banner banner-success" role="status">
      <Icon name="check" size={18} /><span>{s.fichaSaved}</span>
    </div>
  {/if}
</section>

<style>
  /* Flat group: one section heading plus hairline-separated fields.
     No card, no fieldset: the embedding screen owns the single level. */
  .ficha {
    display: flex;
    flex-direction: column;
    gap: var(--sp-3);
    margin-top: var(--sp-2);
  }

  .ficha .eyebrow {
    margin-top: 0;
    margin-bottom: 0;
  }

  .ficha > .field {
    padding-top: var(--sp-3);
    border-top: 1px solid var(--hair);
  }

  .pgroup {
    display: flex;
    flex-direction: column;
    gap: var(--sp-2);
    min-width: 0;
  }

  .group-title {
    margin: 0;
    font-family: var(--sans);
    font-size: var(--fs-base);
    font-weight: 600;
  }

  /* Provisional mark: compact pill chip + proportional confirm pill with
     expanded touch area (keeps ~48px vertical hit target). */
  .mark-row {
    display: flex;
    align-items: center;
    gap: var(--sp-2);
    flex-wrap: wrap;
    margin-bottom: var(--sp-1);
  }

  .chip-warn {
    color: var(--warning);
    border-color: rgba(216, 173, 106, 0.45);
  }

  /* Chip and confirm share one exact box: same height, padding, type. */
  .mark-row .chip,
  .confirm-btn {
    box-sizing: border-box;
    height: 26px;
    min-height: 26px;
    margin: 0;
  }

  .confirm-btn {
    position: relative;
    padding: 0 10px;
    gap: 5px;
    border-radius: var(--rfull);
    font-size: var(--fs-xs);
    font-weight: 500;
    line-height: 1;
    color: var(--success);
    background: rgba(121, 195, 159, 0.16);
    border: 1px solid rgba(121, 195, 159, 0.55);
  }

  .confirm-btn::after {
    content: "";
    position: absolute;
    inset: -10px -4px;
  }

  .confirm-btn:hover:not(:disabled) {
    background: rgba(121, 195, 159, 0.26);
    border-color: var(--success);
  }

  .participant {
    display: flex;
    flex-wrap: wrap;
    gap: var(--sp-2);
    align-items: end;
    padding: var(--sp-2) 0;
    border-top: 1px solid var(--hair);
  }

  .participant:first-of-type {
    border-top: 0;
    padding-top: 0;
  }

  .participant .field {
    margin-top: 0;
    min-width: 0;
  }

  .participant-name {
    flex: 2 1 12rem;
  }

  /* 11rem basis with wrap: side-by-side when it fits, full-width
     below the name on narrow screens — «Entrevistador/a» never
     truncates. */
  .participant-role {
    flex: 1 1 11rem;
  }

  .participant-role select {
    width: 100%;
  }

  /* Framed like the other buttons (hairline box, same radius and touch
     size), danger-tinted so the X still reads as «remove». */
  .remove-btn {
    flex: none;
    width: var(--touch-min);
    height: var(--touch-min);
    color: var(--danger);
    background: var(--raised);
    border: 1px solid rgba(226, 111, 127, 0.45);
    border-radius: var(--r10);
  }

  .remove-btn:hover:not(:disabled) {
    background: rgba(226, 111, 127, 0.12);
    border-color: var(--danger);
    color: var(--danger);
  }

  .add-btn,
  .save-btn {
    width: 100%;
  }

  .save-btn {
    min-height: 56px;
    font-size: var(--fs-md);
  }
</style>
