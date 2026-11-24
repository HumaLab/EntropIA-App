<script lang="ts">
  import { currentStrings, getLang } from "./i18n";
  import { friendlyBackendError } from "./errors";
  import {
    FICHA_FIELDS,
    applyFichaDefaults,
    normalizeFicha,
    validateFicha,
    type FichaInput,
    type ItemType,
  } from "./ficha";
  import { validateParticipants, type ParticipantRow } from "./interview";
  import { getSetting, updateFicha, type ItemDetail } from "./store";

  interface Props {
    item: ItemDetail;
    itemType: ItemType;
    onSaved: (detail: ItemDetail) => void;
  }

  let { item, itemType, onSaved }: Props = $props();
  const s = currentStrings();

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
  let saving = $state(false);
  let error = $state<string | null>(null);
  let saved = $state(false);

  // Refresh when another screen saves the same item.
  $effect(() => {
    void item.revision;
    values = initialValues();
    participants = initialParticipants();
  });

  function errorMessage(keys: string[]): string {
    if (keys.includes("titleMissing")) return s.fichaTitleMissing;
    if (keys.includes("fieldNotForType")) return s.fichaNotForType;
    if (keys.includes("tooManySubjects")) return s.tooManySubjects;
    return s.fichaTooLong;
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
      const merged = applyFichaDefaults({ ...values }, defaults, itemType);
      const problems = validateFicha(merged as FichaInput, itemType);
      if (problems.length > 0) {
        error = errorMessage(problems);
        return;
      }
      let participantsJson: string | undefined;
      if (itemType === "interview") {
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
      const { metadata } = normalizeFicha(merged, itemType);
      const detail = await updateFicha(item.id, JSON.stringify(metadata), participantsJson);
      saved = true;
      onSaved(detail);
    } catch (failure) {
      error = friendlyBackendError(failure, getLang());
    } finally {
      saving = false;
    }
  }
</script>

<section aria-label={s.fichaTitle}>
  <h3>{s.fichaTitle}</h3>
  {#if itemType === "interview"}
    <fieldset>
      <legend>{s.participants}</legend>
      {#each participants as row, index (index)}
        <div class="participant">
          <label>
            {s.participantName}
            <input type="text" bind:value={row.name} disabled={saving} />
          </label>
          <label>
            {s.participantRole}
            <select bind:value={row.role} disabled={saving}>
              <option value="interviewer">{s.interviewerRole}</option>
              <option value="interviewee">{s.intervieweeRole}</option>
            </select>
          </label>
          <button
            type="button"
            onclick={() => {
              participants = participants.filter((_, i) => i !== index);
            }}
            disabled={saving}>{s.removeParticipant}</button
          >
        </div>
      {/each}
      <button
        type="button"
        onclick={() => {
          participants = [...participants, { name: "", role: "interviewee" }];
        }}
        disabled={saving}>{s.addParticipant}</button
      >
    </fieldset>
  {/if}
  {#each FICHA_FIELDS[itemType] as field (field)}
    <label>
      {FIELD_LABEL[field]}
      {#if field === "description" || field === "rights"}
        <textarea bind:value={values[field]} rows="3" disabled={saving}></textarea>
      {:else}
        <input type="text" bind:value={values[field]} disabled={saving} />
      {/if}
    </label>
  {/each}
  <button onclick={() => void submitSave()} disabled={saving}>{s.saveFicha}</button>
  {#if error}
    <p class="error" role="alert">{error}</p>
  {/if}
  {#if saved}
    <p class="ok">{s.fichaSaved}</p>
  {/if}
</section>

<style>
  section {
    display: flex;
    flex-direction: column;
    gap: 0.5rem;
    margin-top: 1rem;
  }

  h3 {
    margin: 0;
  }

  label {
    display: flex;
    flex-direction: column;
    gap: 0.25rem;
  }

  input,
  textarea,
  select {
    padding: 0.5rem;
    font-size: 1rem;
  }

  fieldset {
    border: 1px solid #ccc;
    border-radius: 0.25rem;
    display: flex;
    flex-direction: column;
    gap: 0.5rem;
    padding: 0.5rem;
  }

  .participant {
    display: flex;
    flex-wrap: wrap;
    gap: 0.5rem;
    align-items: end;
  }

  .participant label {
    flex: 1 1 8rem;
  }

  button {
    padding: 0.5rem 1rem;
    font-size: 1rem;
    align-self: start;
  }

  .error {
    color: #b00020;
  }

  .ok {
    color: #1b6b2f;
  }
</style>
