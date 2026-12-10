<script lang="ts">
  import { tick } from "svelte";
  import { getVersion } from "@tauri-apps/api/app";
  import { currentStrings, getLang } from "./i18n";
  import { friendlyBackendError } from "./errors";
  import Icon from "./ui/Icon.svelte";
  import Logo from "./ui/Logo.svelte";
  import PermissionScreen from "./PermissionScreen.svelte";
  import {
    loadThemePreference,
    switchTheme,
    type ThemePreference,
  } from "./theme";
  import {
    applyLanguage,
    clampMlCropLevel,
    disableNativeGps,
    ensurePreciseLocation,
    loadAutoCorrectSettings,
    loadConsentFormula,
    loadFichaDefaultsForm,
    loadGpsEnabled,
    loadLanguage,
    loadMlCropLevel,
    loadMlSettings,
    loadOcrAutoRecognize,
    nextFormulaVersion,
    parseLanguage,
    saveAutoCorrectDocuments,
    saveAutoCorrectPhotos,
    saveConsentFormula,
    saveFichaDefaultsForm,
    saveGpsEnabled,
    saveMlCropLevel,
    saveMlDocOrientation,
    saveMlMode,
    saveMlFlattenAuto,
    saveMlPageCorners,
    saveOcrAutoRecognize,
    type FichaDefaultsForm,
    type MlMode,
  } from "./settings";
  import { resolveGpsToggleAfterPermission } from "./gps";
  import { displayConsentFormula, hasUnreplacedBrackets } from "./interview";
  import ModelsScreen from "./ModelsScreen.svelte";
  import {
    CORNER_MODEL_ID,
    DEWARP_MODEL_ID,
    formatModelBytes,
    listModels,
    modelsUsage,
    OCR_FAST_MODEL_ID,
    ORIENTATION_MODEL_ID,
  } from "./models";
  import { isCornerInstalled, isDewarpInstalled, isFastOcrInstalled, isOrientationInstalled } from "./models-download";
  import {
    clearLanguageSavedNotice,
    consumeLanguageSavedNotice,
    markLanguageSavedNotice,
  } from "./language-notice";
  import { PRIVACY_POLICY_URL, openPrivacyPolicy } from "./privacy";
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
  // I6 S12: precise-permission refusal renders the reusable denied
  // screen (instead of only the banner); the manual «Ver estado»
  // button below opens the same screen on demand.
  let gpsDenied = $state(false);
  let locationHelp = $state(false);
  // I6 S12 license hash copy receipt (one id at a time).
  let copiedLicense = $state<string | null>(null);

  let autoDocs = $state(false);
  let autoPhotos = $state(false);
  let autoBusy = $state(false);
  let autoError = $state<string | null>(null);

  // T51 S7 «Recognize text automatically» (default OFF, stored like
  // the GPS switch under its own key).
  let ocrAuto = $state(false);
  let ocrAutoBusy = $state(false);
  let ocrAutoError = $state<string | null>(null);

  let language = $state<Lang>("es");
  let languageBusy = $state(false);
  // One-shot banner: the App remount ({#key langCur}) drops local state,
  // so the switch arms this module flag and the next mount consumes it.
  // The flag stores the target language and the mount shows the banner
  // only when the runtime language matches it, i.e. when the language
  // really changed. Consumed once per mount (const): the
  // banner renders and the language card scrolls into view after the
  // load below — later visits stay put.
  const languageNotice = consumeLanguageSavedNotice(getLang());
  let languageSaved = $state(languageNotice);
  let languageCard = $state<HTMLElement | null>(null);

  // I1 S13 «Tema»: Sistema/Claro/Oscuro, next to the language switch.
  let theme = $state<ThemePreference>("system");
  let themeBusy = $state(false);
  let themeError = $state<string | null>(null);

  // T6 S7 phase-1c neural processing: mode + per-feature toggle.
  let mlMode = $state<MlMode>("classic");
  let mlDocOrientation = $state(true);
  let mlPageCorners = $state(true);
  // T30-B S7: the automatic-flatten switch (default ON).
  let mlFlattenAuto = $state(true);
  // D6 step 3: the «Recorte automático» slider level (1..5, default 3).
  let cropLevel = $state(3);
  // R3-002: last level known to be persisted. A failed save reloads
  // the stored value so the slider never shows a level not in effect;
  // when the reload also fails this is the fallback to revert to.
  let savedCropLevel = $state(3);
  let mlBusy = $state(false);
  let mlError = $state<string | null>(null);
  // Models sub-screen (in-settings view, like the editor sheets).
  let modelsOpen = $state(false);
  // R2-007 the probe derives from one source (`list_models` entries):
  // bridge reachability, the orientation hint gate, and the used space.
  let modelsAvailable = $state(false);
  let modelsUsageBytes = $state<number | null>(null);
  let orientationInstalled = $state(true);
  let cornersInstalled = $state(true);
  let dewarpInstalled = $state(true);
  // T51 S7 fast-model probe for the automatic-OCR hint.
  let fastOcrInstalled = $state(true);
  // R2-008 the Settings hint never starts a download itself: the id
  // travels to the Models screen, which owns the job (progress +
  // Cancel + failure message), so nothing fires and forgets.
  let pendingModelDownload = $state<string | null>(null);

  let appVersion = $state("…");
  let privacyBusy = $state(false);
  let privacyError = $state<string | null>(null);

  /**
   * R2-007 re-derives the models probe from the backend. Runs on load
   * and every time the Models screen closes (downloads/deletes there
   * must refresh the hint and the used space on return).
   */
  async function refreshModelsProbe(): Promise<void> {
    try {
      const entries = await listModels();
      modelsAvailable = true;
      orientationInstalled = isOrientationInstalled(entries);
      cornersInstalled = isCornerInstalled(entries);
      dewarpInstalled = isDewarpInstalled(entries);
      fastOcrInstalled = isFastOcrInstalled(entries);
      try {
        modelsUsageBytes = (await modelsUsage()).bytes;
      } catch {
        modelsUsageBytes = null;
      }
    } catch {
      // No native bridge (desktop, plain `vite dev`): the models entry
      // stays hidden, never the mode selector (stored settings still
      // apply on the phone).
      modelsAvailable = false;
      modelsUsageBytes = null;
      orientationInstalled = false;
      cornersInstalled = false;
      dewarpInstalled = false;
      fastOcrInstalled = false;
    }
  }

  async function load(): Promise<void> {
    loading = true;
    loadError = null;
    try {
      const [storedFormula, storedDefaults, storedGps, storedAuto, storedLang, storedMl, storedOcrAuto, storedTheme, version] =
        await Promise.all([
          loadConsentFormula(),
          loadFichaDefaultsForm(),
          loadGpsEnabled(),
          loadAutoCorrectSettings(),
          loadLanguage(),
          loadMlSettings(),
          loadOcrAutoRecognize(),
          loadThemePreference(),
          getVersion().catch(() => "dev"),
        ]);
      savedFormula = storedFormula.formula;
      formulaVersion = storedFormula.version;
      defaults = storedDefaults;
      gps = storedGps;
      autoDocs = storedAuto.documents;
      autoPhotos = storedAuto.photos;
      ocrAuto = storedOcrAuto;
      mlMode = storedMl.mode;
      mlDocOrientation = storedMl.docOrientation;
      mlPageCorners = storedMl.pageCorners;
      mlFlattenAuto = storedMl.flattenAuto;
      cropLevel = storedMl.cropLevel;
      savedCropLevel = storedMl.cropLevel;
      language = parseLanguage(storedLang);
      theme = storedTheme;
      // T34 S7: prefill the standard formula when none was saved (the
      // saved text itself is never overwritten here).
      formula = displayConsentFormula(savedFormula, language);
      appVersion = version;
    } catch (failure) {
      loadError = friendlyBackendError(failure, getLang());
    } finally {
      loading = false;
    }
    await refreshModelsProbe();
    if (languageNotice) {
      // One-shot UX: the language remount lands at the top while the
      // banner lives in the language card far below, so bring that card
      // into view. After tick the loaded DOM (and the banner) is mounted;
      // without a DOM (unit tests) or on load error this is a no-op.
      await tick();
      try {
        languageCard?.scrollIntoView?.({ block: "center" });
      } catch {
        // The banner still renders; only the scroll is lost.
      }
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
    gpsDenied = false;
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
      // T37 I8 (a): the current app language travels so the native
      // rationale renders in the app language, not the device locale.
      const permission = await ensurePreciseLocation(getLang());
      const decision = resolveGpsToggleAfterPermission(true, permission.precise);
      if (!decision.enabled) {
        gpsError = s.gpsPermissionDenied;
        gpsDenied = true;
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

  async function toggleAutoDocs(): Promise<void> {
    if (autoBusy) return;
    autoBusy = true;
    autoError = null;
    try {
      const next = !autoDocs;
      await saveAutoCorrectDocuments(next);
      autoDocs = next;
    } catch (failure) {
      autoError = friendlyBackendError(failure, getLang());
    } finally {
      autoBusy = false;
    }
  }

  async function toggleAutoPhotos(): Promise<void> {
    if (autoBusy) return;
    autoBusy = true;
    autoError = null;
    try {
      const next = !autoPhotos;
      await saveAutoCorrectPhotos(next);
      autoPhotos = next;
    } catch (failure) {
      autoError = friendlyBackendError(failure, getLang());
    } finally {
      autoBusy = false;
    }
  }

  /** T51 S7 toggles «Recognize text automatically» (default OFF). */
  async function toggleOcrAuto(): Promise<void> {
    if (ocrAutoBusy) return;
    ocrAutoBusy = true;
    ocrAutoError = null;
    try {
      const next = !ocrAuto;
      await saveOcrAutoRecognize(next);
      ocrAuto = next;
    } catch (failure) {
      ocrAutoError = friendlyBackendError(failure, getLang());
    } finally {
      ocrAutoBusy = false;
    }
  }

  async function switchMlMode(next: MlMode): Promise<void> {
    if (mlBusy || next === mlMode) return;
    mlBusy = true;
    mlError = null;
    try {
      await saveMlMode(next);
      mlMode = next;
    } catch (failure) {
      mlError = friendlyBackendError(failure, getLang());
    } finally {
      mlBusy = false;
    }
  }

  async function toggleMlOrientation(): Promise<void> {
    if (mlBusy) return;
    mlBusy = true;
    mlError = null;
    try {
      const next = !mlDocOrientation;
      await saveMlDocOrientation(next);
      mlDocOrientation = next;
    } catch (failure) {
      mlError = friendlyBackendError(failure, getLang());
    } finally {
      mlBusy = false;
    }
  }

  async function toggleMlCorners(): Promise<void> {
    if (mlBusy) return;
    mlBusy = true;
    mlError = null;
    try {
      const next = !mlPageCorners;
      await saveMlPageCorners(next);
      mlPageCorners = next;
    } catch (failure) {
      mlError = friendlyBackendError(failure, getLang());
    } finally {
      mlBusy = false;
    }
  }

  async function toggleMlFlattenAuto(): Promise<void> {
    if (mlBusy) return;
    mlBusy = true;
    mlError = null;
    try {
      const next = !mlFlattenAuto;
      await saveMlFlattenAuto(next);
      mlFlattenAuto = next;
    } catch (failure) {
      mlError = friendlyBackendError(failure, getLang());
    } finally {
      mlBusy = false;
    }
  }

  /**
   * D6 step 3: one-line explanation per slider position, from the
   * Settings strings (no native round-trip: the names ride on `s`).
   */
  function cropLevelName(level: number): string {
    return (
      [s.mlCropLevel1Name, s.mlCropLevel2Name, s.mlCropLevel3Name, s.mlCropLevel4Name, s.mlCropLevel5Name] as const
    )[Math.min(5, Math.max(1, Math.round(level))) - 1];
  }

  function cropLevelHelp(level: number): string {
    return (
      [s.mlCropLevel1Help, s.mlCropLevel2Help, s.mlCropLevel3Help, s.mlCropLevel4Help, s.mlCropLevel5Help] as const
    )[Math.min(5, Math.max(1, Math.round(level))) - 1];
  }

  async function setMlCropLevel(next: number): Promise<void> {
    if (mlBusy) return;
    const safe = clampMlCropLevel(next);
    cropLevel = safe;
    mlBusy = true;
    mlError = null;
    try {
      await saveMlCropLevel(safe);
      savedCropLevel = safe;
    } catch (failure) {
      mlError = friendlyBackendError(failure, getLang());
      // R3-002: a failed save must not leave the slider on a level
      // that is not in effect — reload the persisted value, and only
      // if that reload also fails revert to the last saved level.
      try {
        cropLevel = await loadMlCropLevel();
        savedCropLevel = cropLevel;
      } catch {
        cropLevel = savedCropLevel;
      }
    } finally {
      mlBusy = false;
    }
  }

  /**
   * T6 S7 gentle hint action: hands the orientation download to the
   * Models screen (which owns the job: progress, Cancel, failures) and
   * opens it. Nothing is added to the capture screens, and nothing
   * fires and forgets here (R2-008).
   */
  function downloadOrientationModel(): void {
    pendingModelDownload = ORIENTATION_MODEL_ID;
    modelsOpen = true;
  }

  /**
   * T5/T6 gentle hint action for the corner model: hands the
   * download to the Models screen (which owns the job) and opens it.
   */
  function downloadCornerModel(): void {
    pendingModelDownload = CORNER_MODEL_ID;
    modelsOpen = true;
  }

  /**
   * T12 B gentle hint action for the dewarp model: hands the
   * download to the Models screen (which owns the job) and opens it.
   */
  function downloadDewarpModel(): void {
    pendingModelDownload = DEWARP_MODEL_ID;
    modelsOpen = true;
  }

  /**
   * T51 S7 gentle hint action for the fast OCR model: hands the
   * download to the Models screen (which owns the job) and opens it.
   */
  function downloadOcrFastModel(): void {
    pendingModelDownload = OCR_FAST_MODEL_ID;
    modelsOpen = true;
  }

  /** R2-007 closing the Models screen re-derives the probe (a download
   * or delete there must refresh the hint and the used space). */
  function closeModels(): void {
    modelsOpen = false;
    pendingModelDownload = null;
    void refreshModelsProbe();
  }

  async function switchAppTheme(next: ThemePreference): Promise<void> {
    if (themeBusy || next === theme) return;
    themeBusy = true;
    themeError = null;
    try {
      await switchTheme(next);
      theme = next;
    } catch (failure) {
      themeError = friendlyBackendError(failure, getLang());
    } finally {
      themeBusy = false;
    }
  }

  async function switchLanguage(next: Lang): Promise<void> {
    if (languageBusy || next === language) return;
    languageBusy = true;
    // Arm first: applyLanguage flips the runtime language synchronously
    // and the App remount can outrun anything armed after the await, so
    // the flag carries the target language and the next mount re-checks
    // it against the runtime language instead of trusting the arm.
    markLanguageSavedNotice(next);
    try {
      await applyLanguage(next);
      language = next;
      languageSaved = true;
    } catch (failure) {
      // applyLanguage swallows storage errors (the runtime switch is the
      // session's source of truth), so this only runs on an unexpected
      // error. Disarm so no later mount shows a stale banner; if the
      // runtime language had already flipped, the remounted screen may
      // still confirm it, which is accurate: the language did change.
      clearLanguageSavedNotice();
      languageSaved = false;
      void friendlyBackendError(failure, getLang());
    } finally {
      languageBusy = false;
    }
  }

  /**
   * T33 S7: opens the privacy policy in the system browser. The URL
   * stays visible as selectable text, so a failure still leaves the
   * address recoverable by hand.
   */
  async function openPrivacy(): Promise<void> {
    if (privacyBusy) return;
    privacyBusy = true;
    privacyError = null;
    try {
      await openPrivacyPolicy();
    } catch (failure) {
      privacyError = friendlyBackendError(failure, getLang());
    } finally {
      privacyBusy = false;
    }
  }

  /** I6 S12 index row scroll: plain anchor scroll, no routing. */
  function scrollToSec(id: string): void {
    try {
      document.getElementById(id)?.scrollIntoView({ block: "start" });
    } catch {
      // No DOM (unit tests): the rows simply do nothing.
    }
  }

  /** I6 S12 current theme label for the index row sub. */
  function themeSub(): string {
    if (theme === "light") return s.themeLight;
    if (theme === "dark") return s.themeDark;
    return s.themeSystem;
  }

  /**
   * I6 S12 license hash copy (same clipboard pattern as OcrPanel):
   * the hash stays selectable, so a missing clipboard still leaves
   * the manual path instead of an error.
   */
  async function copyLicenseHash(entry: { id: string; commit: string }): Promise<void> {
    copiedLicense = null;
    try {
      await navigator.clipboard.writeText(entry.commit);
      copiedLicense = entry.id;
    } catch {
      copiedLicense = null;
    }
  }

  // Refresh when the language changes elsewhere (App remounts on switch).

  $effect(() => {
    void load();
  });
</script>

<div class="settings">
  {#if modelsOpen}
    <ModelsScreen onBack={closeModels} autoStartId={pendingModelDownload} />
  {:else if loading}
    <p class="loading" role="status">{s.loading}</p>
    <div class="skeleton" aria-hidden="true"></div>
  {:else if loadError}
    <div class="banner banner-danger" role="alert">
      <Icon name="warning" size={18} /><span>{loadError}</span>
    </div>
    <button type="button" class="btn btn-ghost" onclick={() => void load()}>{s.retry}</button>
  {:else}
    <!-- I6 S12 index (07 `setidx`): icon rows scrolling to sections,
      no routing. Titles avoid the exact section strings the E2E flows
      tap by text (Maestro matches exact text). -->
    <nav class="setidx" aria-label={s.settings}>
      <button type="button" class="setidx-row" onclick={() => scrollToSec("sec-consent")}>
        <span class="setidx-ic" aria-hidden="true"><Icon name="shield" size={22} /></span>
        <span class="row-text">
          <strong>{s.settingsIndexConsent}</strong>
          <small>{s.settingsIndexConsentSub}</small>
        </span>
      </button>
      <button type="button" class="setidx-row" onclick={() => scrollToSec("sec-ficha")}>
        <span class="setidx-ic" aria-hidden="true"><Icon name="txt" size={22} /></span>
        <span class="row-text">
          <strong>{s.settingsIndexFicha}</strong>
          <small>{s.settingsIndexFichaSub}</small>
        </span>
      </button>
      <button type="button" class="setidx-row" onclick={() => scrollToSec("sec-gps")}>
        <span class="setidx-ic" aria-hidden="true"><Icon name="gps" size={22} /></span>
        <span class="row-text">
          <strong>{s.settingsIndexGps}</strong>
          <small>{gps ? s.gpsOn : s.gpsOff}</small>
        </span>
      </button>
      <button type="button" class="setidx-row" onclick={() => scrollToSec("sec-capture")}>
        <span class="setidx-ic" aria-hidden="true"><Icon name="foto" size={22} /></span>
        <span class="row-text">
          <strong>{s.settingsIndexCapture}</strong>
          <small>{s.settingsIndexCaptureSub}</small>
        </span>
      </button>
      <button type="button" class="setidx-row" onclick={() => scrollToSec("sec-language")}>
        <span class="setidx-ic" aria-hidden="true"><Icon name="globe" size={22} /></span>
        <span class="row-text">
          <strong>{s.languageLabel}</strong>
          <small>ES · EN</small>
        </span>
      </button>
      <button type="button" class="setidx-row" onclick={() => scrollToSec("sec-theme")}>
        <span class="setidx-ic" aria-hidden="true"><Icon name="settings" size={22} /></span>
        <span class="row-text">
          <strong>{s.themeLabel}</strong>
          <small>{themeSub()}</small>
        </span>
      </button>
      <button type="button" class="setidx-row" onclick={() => scrollToSec("sec-models")}>
        <span class="setidx-ic" aria-hidden="true"><Icon name="down" size={22} /></span>
        <span class="row-text">
          <strong>{s.modelsTitle}</strong>
          <small>
            {#if modelsUsageBytes !== null}
              {s.spaceUsed}: {formatModelBytes(modelsUsageBytes)}
            {:else}
              {s.modelsTitle}
            {/if}
          </small>
        </span>
      </button>
      <button type="button" class="setidx-row" onclick={() => scrollToSec("sec-licenses")}>
        <span class="setidx-ic" aria-hidden="true"><Icon name="info" size={22} /></span>
        <span class="row-text">
          <strong>{s.settingsIndexPrivacy}</strong>
          <small>{s.settingsIndexPrivacySub}</small>
        </span>
      </button>
    </nav>
    <section class="card" id="sec-consent" aria-label={s.consentFormulaLabel}>
      <h3 class="eyebrow">{s.consentFormulaLabel}</h3>
      <p class="hint">{s.consentFormulaHelp}</p>
      <div class="field">
        <label class="field-label" for="consent-formula">{s.consentFormulaLabel}</label>
        <textarea
          id="consent-formula"
          class="quote-input"
          bind:value={formula}
          rows="4"
          disabled={formulaBusy}
        ></textarea>
      </div>
      {#if hasUnreplacedBrackets(formula)}
        <div class="banner banner-warning" role="status">
          <Icon name="warning" size={18} /><span>{s.consentBracketWarning}</span>
        </div>
      {/if}
      <p class="meta">{s.formulaVersionLabel}: {formulaVersion}</p>
      <button
        type="button"
        class="btn btn-secondary"
        onclick={() => void saveFormula()}
        disabled={formulaBusy}
      >
        {s.save}
      </button>
      {#if formulaError}
        <div class="banner banner-danger" role="alert">
          <Icon name="warning" size={18} /><span>{formulaError}</span>
        </div>
      {/if}
      {#if formulaSaved}
        <div class="banner banner-success" role="status">
          <Icon name="check" size={18} /><span>{s.formulaSaved}</span>
        </div>
      {/if}
    </section>

    <section class="card" id="sec-ficha" aria-label={s.defaultsTitle}>
      <h3 class="eyebrow">{s.defaultsTitle}</h3>
      <div class="field">
        <label class="field-label" for="defaults-name">{s.defaultName}</label>
        <input id="defaults-name" type="text" bind:value={defaults.name} maxlength={200} disabled={defaultsBusy} />
      </div>
      <div class="field">
        <label class="field-label" for="defaults-coverage">{s.defaultCoverage}</label>
        <input id="defaults-coverage" type="text" bind:value={defaults.coverage} maxlength={500} disabled={defaultsBusy} />
      </div>
      <div class="field">
        <label class="field-label" for="defaults-language">{s.defaultLanguage}</label>
        <input id="defaults-language" type="text" bind:value={defaults.language} maxlength={64} disabled={defaultsBusy} />
      </div>
      <div class="field">
        <label class="field-label" for="defaults-source">{s.defaultSource}</label>
        <input id="defaults-source" type="text" bind:value={defaults.source} maxlength={500} disabled={defaultsBusy} />
      </div>
      <div class="field">
        <label class="field-label" for="defaults-rights">{s.defaultRights}</label>
        <input id="defaults-rights" type="text" bind:value={defaults.rights} maxlength={2000} disabled={defaultsBusy} />
      </div>
      <button
        type="button"
        class="btn btn-secondary"
        onclick={() => void saveDefaults()}
        disabled={defaultsBusy}
      >
        {s.save}
      </button>
      {#if defaultsError}
        <div class="banner banner-danger" role="alert">
          <Icon name="warning" size={18} /><span>{defaultsError}</span>
        </div>
      {/if}
      {#if defaultsSaved}
        <div class="banner banner-success" role="status">
          <Icon name="check" size={18} /><span>{s.defaultsSaved}</span>
        </div>
      {/if}
    </section>

    <section class="card" id="sec-gps" aria-label={s.gpsLabel}>
      <h3 class="eyebrow">{s.gpsLabel}</h3>
      <label class="switch-row">
        <span class="switch-text">
          <strong>{s.gpsLabel} · {gps ? s.gpsOn : s.gpsOff}</strong>
          <small>{s.gpsHelp}</small>
        </span>
        <input
          type="checkbox"
          class="switch"
          checked={gps}
          disabled={gpsBusy}
          onchange={() => void toggleGps()}
          aria-label={`${s.gpsLabel} · ${gps ? s.gpsOn : s.gpsOff}`}
        />
      </label>
      {#if gpsError}
        <div class="banner banner-danger" role="alert">
          <Icon name="warning" size={18} /><span>{gpsError}</span>
        </div>
      {/if}
      <button
        type="button"
        class="btn btn-ghost"
        onclick={() => {
          locationHelp = true;
        }}
      >
        {s.gpsPermissionView}
      </button>
    </section>
    {#if gpsDenied || locationHelp}
      <PermissionScreen
        kind="location"
        backLabel={s.permBackSettings}
        onBack={() => {
          gpsDenied = false;
          locationHelp = false;
        }}
      />
    {/if}

    <div id="sec-capture">
    <section class="card" aria-label={s.autoCorrectTitle}>
      <h3 class="eyebrow">{s.autoCorrectTitle}</h3>
      <p class="hint">{s.autoCorrectHelp}</p>
      <label class="switch-row">
        <span class="switch-text">
          <strong>{s.autoCorrectDocuments}</strong>
        </span>
        <input
          type="checkbox"
          class="switch"
          checked={autoDocs}
          disabled={autoBusy}
          onchange={() => void toggleAutoDocs()}
          aria-label={s.autoCorrectDocuments}
        />
      </label>
      <label class="switch-row">
        <span class="switch-text">
          <strong>{s.autoCorrectPhotos}</strong>
        </span>
        <input
          type="checkbox"
          class="switch"
          checked={autoPhotos}
          disabled={autoBusy}
          onchange={() => void toggleAutoPhotos()}
          aria-label={s.autoCorrectPhotos}
        />
      </label>
      {#if autoError}
        <div class="banner banner-danger" role="alert">
          <Icon name="warning" size={18} /><span>{autoError}</span>
        </div>
      {/if}
    </section>

    <section class="card" aria-label={s.processingTitle}>
      <h3 class="eyebrow">{s.processingTitle}</h3>
      <p class="hint">{s.processingHelp}</p>
      <div class="seg" role="group" aria-label={s.processingTitle}>
        <button
          type="button"
          aria-pressed={mlMode === "classic"}
          onclick={() => void switchMlMode("classic")}
          disabled={mlBusy}
        >
          <span class="seg-label">{s.mlModeClassic}</span>
        </button>
        <button
          type="button"
          aria-pressed={mlMode === "smart"}
          onclick={() => void switchMlMode("smart")}
          disabled={mlBusy}
        >
          <span class="seg-label">{s.mlModeSmart}</span>
        </button>
        <button
          type="button"
          aria-pressed={mlMode === "advanced"}
          onclick={() => void switchMlMode("advanced")}
          disabled={mlBusy}
        >
          <span class="seg-label">{s.mlModeAdvanced}</span>
        </button>
      </div>
      <p class="hint">
        {mlMode === "advanced"
          ? s.mlModeAdvancedHelp
          : mlMode === "smart"
            ? s.mlModeSmartHelp
            : s.mlModeClassicHelp}
      </p>
      <details class="disclosure">
        <summary>{s.advancedTitle}</summary>
      <label class="switch-row">
        <span class="switch-text">
          <strong>{s.mlOrientationLabel}</strong>
          <small>{s.mlOrientationHelp}</small>
        </span>
        <input
          type="checkbox"
          class="switch"
          checked={mlDocOrientation}
          disabled={mlBusy}
          onchange={() => void toggleMlOrientation()}
          aria-label={s.mlOrientationLabel}
        />
      </label>
      <label class="switch-row">
        <span class="switch-text">
          <strong>{s.mlCornersLabel}</strong>
          <small>{s.mlCornersHelp}</small>
        </span>
        <input
          type="checkbox"
          class="switch"
          checked={mlPageCorners}
          disabled={mlBusy}
          onchange={() => void toggleMlCorners()}
          aria-label={s.mlCornersLabel}
        />
      </label>
      {#if mlMode === "advanced"}
        <label class="switch-row">
          <span class="switch-text">
            <strong>{s.mlFlattenAutoLabel}</strong>
            <small>{s.mlFlattenAutoHelp}</small>
          </span>
          <input
            type="checkbox"
            class="switch"
            checked={mlFlattenAuto}
            disabled={mlBusy}
            onchange={() => void toggleMlFlattenAuto()}
            aria-label={s.mlFlattenAutoLabel}
          />
        </label>
      {/if}
      {#if mlMode !== "classic" && mlPageCorners}
        <div class="switch-row">
          <span class="switch-text">
            <strong>{s.mlCropLevelLabel} · {cropLevelName(cropLevel)}</strong>
            <small>{s.mlCropLevelHelp}</small>
          </span>
        </div>
        <div class="crop-slider">
          <span class="crop-end" aria-hidden="true">{s.mlCropLevel1Name}</span>
          <input
            type="range"
            min="1"
            max="5"
            step="1"
            value={cropLevel}
            disabled={mlBusy}
            aria-label={s.mlCropLevelLabel}
            aria-valuetext={cropLevelName(cropLevel)}
            oninput={(event) => {
              cropLevel = Number(event.currentTarget.value);
            }}
            onchange={() => void setMlCropLevel(cropLevel)}
          />
          <span class="crop-end" aria-hidden="true">{s.mlCropLevel5Name}</span>
        </div>
        <p class="hint">{cropLevelHelp(cropLevel)}</p>
        <button
          type="button"
          class="btn btn-ghost"
          disabled={mlBusy || cropLevel === 3}
          onclick={() => void setMlCropLevel(3)}
        >
          {s.mlCropLevelReset}
        </button>
      {/if}
      {#if mlError}
        <div class="banner banner-danger" role="alert">
          <Icon name="warning" size={18} /><span>{mlError}</span>
        </div>
      {/if}
      {#if mlMode === "smart" && (!orientationInstalled || !cornersInstalled) && modelsAvailable}
        <div class="banner banner-warning" role="status">
          <Icon name="warning" size={18} /><span>{s.modelsHintSmart}</span>
        </div>
        {#if !orientationInstalled}
          <button
            type="button"
            class="btn btn-secondary"
            onclick={() => downloadOrientationModel()}
          >
            {s.modelDownload}
          </button>
        {/if}
        {#if !cornersInstalled}
          <button
            type="button"
            class="btn btn-secondary"
            onclick={() => downloadCornerModel()}
          >
            {s.modelDownload}
          </button>
        {/if}
      {/if}
      {#if mlMode === "advanced" && !dewarpInstalled && modelsAvailable}
        <div class="banner banner-warning" role="status">
          <Icon name="warning" size={18} /><span>{s.modelsHintAdvanced}</span>
        </div>
        <button
          type="button"
          class="btn btn-secondary"
          onclick={() => downloadDewarpModel()}
        >
          {s.modelDownload}
        </button>
      {/if}
      </details>
    </section>
    </div>

    {#if modelsAvailable}
      <section class="card" id="sec-models" aria-label={s.modelsTitle}>
        <h3 class="eyebrow">{s.modelsTitle}</h3>
        {#if modelsUsageBytes !== null}
          <p class="hint">{s.spaceUsed}: {formatModelBytes(modelsUsageBytes)}</p>
        {/if}
        <button
          type="button"
          class="btn btn-secondary"
          onclick={() => (modelsOpen = true)}
        >
          {s.modelsManage}
        </button>
      </section>
    {/if}

    <section class="card" aria-label={s.ocrAutoTitle}>
      <h3 class="eyebrow">{s.ocrAutoTitle}</h3>
      <p class="hint">{s.ocrAutoHelp}</p>
      <label class="switch-row">
        <span class="switch-text">
          <strong>{s.ocrAutoLabel}</strong>
        </span>
        <input
          type="checkbox"
          class="switch"
          checked={ocrAuto}
          disabled={ocrAutoBusy}
          onchange={() => void toggleOcrAuto()}
          aria-label={s.ocrAutoLabel}
        />
      </label>
      {#if ocrAutoError}
        <div class="banner banner-danger" role="alert">
          <Icon name="warning" size={18} /><span>{ocrAutoError}</span>
        </div>
      {/if}
      {#if ocrAuto && !fastOcrInstalled && modelsAvailable}
        <div class="banner banner-warning" role="status">
          <Icon name="warning" size={18} /><span>{s.ocrModelMissing}</span>
        </div>
        <button
          type="button"
          class="btn btn-secondary"
          onclick={() => downloadOcrFastModel()}
        >
          {s.modelDownload}
        </button>
      {/if}
    </section>

    <section class="card" id="sec-language" aria-label={s.languageLabel} bind:this={languageCard}>
      <h3 class="eyebrow">{s.languageLabel}</h3>
      <div class="seg" role="group" aria-label={s.languageLabel}>
        <button
          type="button"
          aria-pressed={language === "es"}
          onclick={() => void switchLanguage("es")}
          disabled={languageBusy}
        >
          Español
        </button>
        <button
          type="button"
          aria-pressed={language === "en"}
          onclick={() => void switchLanguage("en")}
          disabled={languageBusy}
        >
          English
        </button>
      </div>
      {#if languageSaved}
        <div class="banner banner-success" role="status">
          <Icon name="check" size={18} /><span>{s.languageSaved}</span>
        </div>
      {/if}
    </section>

    <section class="card" id="sec-theme" aria-label={s.themeLabel}>
      <h3 class="eyebrow">{s.themeLabel}</h3>
      <div class="seg" role="group" aria-label={s.themeLabel}>
        <button
          type="button"
          aria-pressed={theme === "system"}
          onclick={() => void switchAppTheme("system")}
          disabled={themeBusy}
        >
          {s.themeSystem}
        </button>
        <button
          type="button"
          aria-pressed={theme === "light"}
          onclick={() => void switchAppTheme("light")}
          disabled={themeBusy}
        >
          {s.themeLight}
        </button>
        <button
          type="button"
          aria-pressed={theme === "dark"}
          onclick={() => void switchAppTheme("dark")}
          disabled={themeBusy}
        >
          {s.themeDark}
        </button>
      </div>
      {#if themeError}
        <div class="banner banner-danger" role="alert">
          <Icon name="warning" size={18} /><span>{themeError}</span>
        </div>
      {/if}
    </section>

    <section class="card" id="sec-licenses" aria-label={s.licensesTitle}>
      <h3 class="eyebrow">{s.licensesTitle}</h3>
      {#each THIRD_PARTY_LICENSES as entry (entry.id)}
        <div class="licrow">
          <p class="lichead"><strong>{entry.project} · {entry.license}</strong></p>
          <p class="licurl">{entry.repository}</p>
          <p class="lichash">
            <code class="mono">{entry.commit}</code>
            <button
              type="button"
              class="btn btn-ghost lichash-btn"
              onclick={() => void copyLicenseHash(entry)}
              aria-label="{s.licensesCopy} {entry.project}"
            >
              <Icon name="copy" size={18} />{s.licensesCopy}
            </button>
          </p>
          {#if copiedLicense === entry.id}
            <p class="meta" role="status">{s.licenseCopied}</p>
          {/if}
          <p class="hint">{entry.notice}</p>
          <details class="disclosure">
            <summary>{s.licensesShowLicense}</summary>
            <pre>{APACHE_2_0_TEXT}</pre>
          </details>
        </div>
      {/each}
    </section>

    <section class="card" id="sec-privacy" aria-label={s.privacyPolicyTitle}>
      <h3 class="eyebrow">{s.privacyPolicyTitle}</h3>
      <p class="hint">{s.privacyPolicyHelp}</p>
      <p class="privacy-url">{PRIVACY_POLICY_URL}</p>
      <button
        type="button"
        class="btn btn-secondary"
        onclick={() => void openPrivacy()}
        disabled={privacyBusy}
      >
        {s.privacyPolicyOpen}
      </button>
      {#if privacyError}
        <div class="banner banner-danger" role="alert">
          <Icon name="warning" size={18} /><span>{privacyError}</span>
        </div>
      {/if}
    </section>

    <footer class="version-footer">
      <span class="brand-mark" aria-hidden="true"><Logo size={22} /></span>
      <div>
        <p class="version">{s.appTitle} · {s.versionLabel} {appVersion}</p>
        <p class="version">{s.developedBy} · hlab.com.ar</p>
      </div>
    </footer>
  {/if}
</div>

<style>
  .settings {
    display: flex;
    flex-direction: column;
    gap: var(--sp-3);
  }

  /* I6 S12 index (07 `setidx`): icon rows scrolling to sections. */
  .setidx {
    display: flex;
    flex-direction: column;
    background: var(--surface);
    border: 1px solid var(--hair);
    border-radius: var(--r12);
    overflow: hidden;
  }

  .setidx-row {
    display: flex;
    align-items: center;
    gap: var(--sp-3);
    min-height: var(--touch-min);
    padding: var(--sp-2) var(--sp-3);
    background: none;
    border: none;
    border-top: 1px solid var(--hair);
    border-radius: 0;
    text-align: start;
  }

  .setidx-row:first-child {
    border-top: none;
  }

  .setidx-ic {
    flex: none;
    color: var(--accent);
    display: flex;
    align-items: center;
  }

  .setidx-row .row-text {
    flex: 1 1 auto;
    min-width: 0;
  }

  /* I6 S12 license rows: URL + hash stay visible and selectable. */
  .licrow {
    border-top: 1px solid var(--hair);
    padding: var(--sp-2) 0;
  }

  .licrow:first-of-type {
    border-top: none;
  }

  .lichead {
    margin: 0 0 var(--sp-1);
    font-size: var(--fs-base);
  }

  .licurl {
    margin: 0 0 var(--sp-1);
    font-size: var(--fs-sm);
    color: var(--secondary);
    user-select: text;
    -webkit-user-select: text;
    overflow-wrap: anywhere;
  }

  .lichash {
    display: flex;
    align-items: center;
    gap: var(--sp-2);
    flex-wrap: wrap;
    margin: 0 0 var(--sp-1);
  }

  .lichash code {
    overflow-wrap: anywhere;
  }

  .lichash-btn {
    flex: none;
  }

  .quote-input {
    font-family: var(--serif);
    font-size: var(--fs-md);
    line-height: var(--lh-body);
    border-left: 4px solid var(--accent);
    white-space: pre-wrap;
  }

  .switch-text {
    display: flex;
    flex-direction: column;
    gap: var(--sp-1);
  }

  .switch-text strong {
    font-size: var(--fs-base);
  }

  .switch-text small {
    font-size: var(--fs-sm);
    color: var(--muted);
  }

  .crop-slider {
    display: flex;
    align-items: center;
    min-width: 0;
    gap: var(--sp-2);
  }

  .crop-slider input[type="range"] {
    flex: 1 1 0;
    min-width: 0;
    min-height: var(--touch-min);
  }

  /* Slider end labels («Prudente»/«Decidido»): they shrink and wrap
     instead of pushing the slider out at 320 dp + large fonts. */
  .crop-end {
    flex: 0 1 auto;
    min-width: 0;
    max-width: 32%;
    font-size: var(--fs-sm);
    color: var(--muted);
    text-align: center;
    overflow-wrap: anywhere;
  }

  /* Segmented labels wrap inside their equal share of the pill. */
  .seg button {
    display: flex;
    flex-direction: column;
    align-items: center;
    justify-content: center;
    gap: 2px;
  }

  .seg-label {
    min-width: 0;
    max-width: 100%;
    overflow-wrap: anywhere;
    hyphens: auto;
    text-align: center;
    line-height: var(--lh-tight);
  }

  /* Phone widths (320-430 dp): three segments share ~90 px each, so
     the labels drop one type step and tighten their side padding. */
  @media (max-width: 26rem) {
    .seg button {
      font-size: var(--fs-sm);
      padding-inline: 2px;
    }
  }

  .disclosure {
    border-top: 1px solid var(--hair);
    padding: var(--sp-2) 0;
  }

  .disclosure summary {
    min-height: var(--touch-min);
    display: flex;
    align-items: center;
    gap: var(--sp-2);
    cursor: pointer;
    list-style: none;
  }

  .disclosure summary::-webkit-details-marker {
    display: none;
  }

  .disclosure pre {
    white-space: pre-wrap;
    word-break: break-word;
    font-size: var(--fs-xs);
    color: var(--secondary);
    background: var(--ambient);
    border: 1px solid var(--hair);
    border-radius: var(--r8);
    padding: var(--sp-3);
    max-height: 12rem;
    overflow: auto;
  }

  /* T33 S7: the policy URL stays visible (and selectable) even when
     the browser can't open, so it wraps instead of overflowing. */
  .privacy-url {
    user-select: text;
    -webkit-user-select: text;
    overflow-wrap: anywhere;
    font-size: var(--fs-sm);
    color: var(--secondary);
  }

  .version-footer {
    display: flex;
    align-items: center;
    justify-content: center;
    gap: var(--sp-2);
    padding: var(--sp-3) 0 var(--sp-2);
  }
</style>
