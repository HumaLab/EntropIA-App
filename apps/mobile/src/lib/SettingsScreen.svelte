<script lang="ts">
  import { currentStrings, getLang } from "./i18n";
  import { friendlyBackendError } from "./errors";
  import {
    applyLanguage,
    disableNativeGps,
    ensurePreciseLocation,
    loadConsentFormula,
    loadFichaDefaultsForm,
    loadGpsEnabled,
    loadLanguage,
    nextFormulaVersion,
    parseLanguage,
    saveConsentFormula,
    saveFichaDefaultsForm,
    saveGpsEnabled,
    type FichaDefaultsForm,
  } from "./settings";
  import { resolveGpsToggleAfterPermission } from "./gps";
  import { APACHE_2_0_TEXT, THIRD_PARTY_LICENSES } from "./licenses";
  import type { Lang } from "./i18n";

  const s = currentStrings();

  let loading = $state(true);
  let loadError = $state<string | null>(null);

  let formula = $state("");
  let savedFormula = $state("");
  let formulaVersion = $state(1);
  let formulaBusy = $state(false);
  let formulaError = $state<string | null>(null);
  let formulaSaved = $state(false);

  let defaults = $state<FichaDefaultsForm>({
    name: "",
    coverage: "",
    language: "",
    source: "",
    rights: "",
  });
  let defaultsBusy = $state(false);
  let defaultsError = $state<string | null>(null);
  let defaultsSaved = $state(false);

  let gps = $state(false);
  let gpsBusy = $state(false);
  let gpsError = $state<string | null>(null);

  let language = $state<Lang>("es");
  let languageBusy = $state(false);
  let languageSaved = $state(false);

  async function load(): Promise<void> {
    loading = true;
    loadError = null;
    try {
      const [storedFormula, storedDefaults, storedGps, storedLang] = await Promise.all([
        loadConsentFormula(),
        loadFichaDefaultsForm(),
        loadGpsEnabled(),
        loadLanguage(),
      ]);
      formula = storedFormula.formula;
      savedFormula = storedFormula.formula;
      formulaVersion = storedFormula.version;
      defaults = storedDefaults;
      gps = storedGps;
      language = parseLanguage(storedLang);
    } catch (failure) {
      loadError = friendlyBackendError(failure, getLang());
    } finally {
      loading = false;
    }
  }

  async function saveFormula(): Promise<void> {
    if (formulaBusy) return;
    formulaBusy = true;
    formulaError = null;
    formulaSaved = false;
    try {
      nextFormulaVersion(savedFormula, formulaVersion, formula);
      const saved = await saveConsentFormula(formula);
      formula = saved.formula;
      savedFormula = saved.formula;
      formulaVersion = saved.version;
      formulaSaved = true;
    } catch (failure) {
      const message = failure instanceof Error ? failure.message : String(failure ?? "");
      formulaError = message === "formulaTooLong" ? s.formulaTooLong : friendlyBackendError(failure, getLang());
    } finally {
      formulaBusy = false;
    }
  }

  async function saveDefaults(): Promise<void> {
    if (defaultsBusy) return;
    defaultsBusy = true;
    defaultsError = null;
    defaultsSaved = false;
    try {
      await saveFichaDefaultsForm(defaults);
      defaultsSaved = true;
    } catch (failure) {
      defaultsError = friendlyBackendError(failure, getLang());
    } finally {
      defaultsBusy = false;
    }
  }

  async function toggleGps(): Promise<void> {
    if (gpsBusy) return;
    gpsBusy = true;
    gpsError = null;
    try {
      const next = !gps;
      if (!next) {
        // Also clear the native switch: GPS off writes no location (R1 fix).
        await disableNativeGps();
        await saveGpsEnabled(false);
        gps = false;
        return;
      }
      // Turning on needs precise location through the plugin permission
      // mechanism; denying precise keeps GPS off with a clear message.
      const permission = await ensurePreciseLocation();
      const decision = resolveGpsToggleAfterPermission(true, permission.precise);
      if (!decision.enabled) {
        gpsError = s.gpsPermissionDenied;
        return;
      }
      await saveGpsEnabled(true);
      gps = true;
    } catch (failure) {
      gpsError = friendlyBackendError(failure, getLang());
    } finally {
      gpsBusy = false;
    }
  }

  async function switchLanguage(next: Lang): Promise<void> {
    if (languageBusy || next === language) return;
    languageBusy = true;
    try {
      await applyLanguage(next);
      language = next;
      languageSaved = true;
    } catch (failure) {
      void friendlyBackendError(failure, getLang());
    } finally {
      languageBusy = false;
    }
  }

  // Refresh when the language changes elsewhere (App remounts on switch).

  $effect(() => {
    void load();
  });
</script>

<section aria-label={s.settings}>
  <h2>{s.settings}</h2>
  {#if loading}
    <p>{s.loading}</p>
  {:else if loadError}
    <p class="error" role="alert">{loadError}</p>
    <button onclick={() => void load()}>{s.retry}</button>
  {:else}
    <section aria-label={s.consentFormulaLabel}>
      <h3>{s.consentFormulaLabel}</h3>
      <p class="hint">{s.consentFormulaHelp}</p>
      <label>
        {s.consentFormulaLabel}
        <textarea bind:value={formula} rows="4" disabled={formulaBusy}></textarea>
      </label>
      <p>{s.formulaVersionLabel}: {formulaVersion}</p>
      <button onclick={() => void saveFormula()} disabled={formulaBusy}>{s.save}</button>
      {#if formulaError}
        <p class="error" role="alert">{formulaError}</p>
      {/if}
      {#if formulaSaved}
        <p class="ok">{s.formulaSaved}</p>
      {/if}
    </section>

    <section aria-label={s.defaultsTitle}>
      <h3>{s.defaultsTitle}</h3>
      <label>
        {s.defaultName}
        <input type="text" bind:value={defaults.name} maxlength={200} disabled={defaultsBusy} />
      </label>
      <label>
        {s.defaultCoverage}
        <input type="text" bind:value={defaults.coverage} maxlength={500} disabled={defaultsBusy} />
      </label>
      <label>
        {s.defaultLanguage}
        <input type="text" bind:value={defaults.language} maxlength={64} disabled={defaultsBusy} />
      </label>
      <label>
        {s.defaultSource}
        <input type="text" bind:value={defaults.source} maxlength={500} disabled={defaultsBusy} />
      </label>
      <label>
        {s.defaultRights}
        <input type="text" bind:value={defaults.rights} maxlength={2000} disabled={defaultsBusy} />
      </label>
      <button onclick={() => void saveDefaults()} disabled={defaultsBusy}>{s.save}</button>
      {#if defaultsError}
        <p class="error" role="alert">{defaultsError}</p>
      {/if}
      {#if defaultsSaved}
        <p class="ok">{s.defaultsSaved}</p>
      {/if}
    </section>

    <section aria-label={s.gpsLabel}>
      <h3>{s.gpsLabel}: {gps ? s.gpsOn : s.gpsOff}</h3>
      <p class="hint">{s.gpsHelp}</p>
      <button onclick={() => void toggleGps()} disabled={gpsBusy}>
        {gps ? s.gpsTurnOff : s.gpsTurnOn}
      </button>
      {#if gpsError}
        <p class="error" role="alert">{gpsError}</p>
      {/if}
    </section>

    <section aria-label={s.languageLabel}>
      <h3>{s.languageLabel}</h3>
      <div class="buttons">
        <button
          onclick={() => void switchLanguage("es")}
          disabled={languageBusy || language === "es"}
        >
          Español
        </button>
        <button
          onclick={() => void switchLanguage("en")}
          disabled={languageBusy || language === "en"}
        >
          English
        </button>
      </div>
      {#if languageSaved}
        <p class="ok">{s.languageSaved}</p>
      {/if}
    </section>

    <section aria-label={s.licensesTitle}>
      <h3>{s.licensesTitle}</h3>
      {#each THIRD_PARTY_LICENSES as entry (entry.id)}
        <h4>{entry.project} · {entry.license}</h4>
        <p class="hint">{entry.notice}</p>
        <p class="hint">{entry.repository} · {entry.commit}</p>
        <details>
          <summary>{s.licensesShowLicense}</summary>
          <pre>{APACHE_2_0_TEXT}</pre>
        </details>
      {/each}
    </section>
  {/if}
</section>

<style>
  section {
    width: min(28rem, 100%);
  }

  h3 {
    font-size: 1rem;
    margin: 1rem 0 0;
  }

  h4 {
    font-size: 0.95rem;
    margin: 0.75rem 0 0;
  }

  pre {
    white-space: pre-wrap;
    word-break: break-word;
    font-size: 0.75rem;
  }

  label {
    display: flex;
    flex-direction: column;
    gap: 0.25rem;
    margin-top: 0.5rem;
  }

  input,
  textarea {
    padding: 0.5rem;
    font-size: 1rem;
  }

  .buttons {
    display: flex;
    gap: 0.5rem;
    margin-top: 0.5rem;
  }

  button {
    padding: 0.5rem 1rem;
    font-size: 1rem;
    align-self: start;
    margin-top: 0.5rem;
  }

  .hint {
    font-size: 0.85rem;
    color: #555;
  }

  .error {
    color: #ff7a7a;
  }

  .ok {
    color: #1b6b2f;
  }
</style>
