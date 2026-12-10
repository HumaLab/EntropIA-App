<script lang="ts">
  import { untrack } from "svelte";
  import { classifySwipe, type SwipeDirection } from "./swipe-nav";
  import { currentStrings, getLang, stringsFor } from "./i18n";
  import { friendlyBackendError } from "./errors";
  import Icon from "./ui/Icon.svelte";
  import {
    clampQuadPoint,
    isUsableQuad,
    pointsFromEditQuad,
    resolveInitialPerspectiveQuad,
  } from "./quad-editor";
  import type { EditFilter, Point, Rect } from "./image-edit";
  import { clampCropRect, dragCropRect, type CropHandle } from "./crop-box";
  import {
    PX_PER_DEGREE,
    STRAIGHTEN_MAX,
    STRAIGHTEN_MIN,
    angleFromDrag,
    clampStraightenAngle,
    formatStraightenAngle,
    rulerTicksTransform,
    snapStraightenAngle,
  } from "./straighten-dial";
  import {
    clientDeltaToImageDelta,
    clientPointToImageNorm,
    containFit,
    rotationFitScale,
    type FrameSize,
  } from "./rotation-fit";
  import {
    AUTOSAVE_DEBOUNCE_MS,
    bindDrainOnHide,
    EditAutosaver,
    type AutosaveStatus,
  } from "./edit-autosave";
  import {
    OverlayController,
    isEditorState,
    isViewerState,
  } from "./overlay-history";
  import {
    editParamsToOptions,
    emptyEditParams,
    hasEdits,
    parseEditParams,
    resolveInitialEdit,
    serializeEditParams,
    type EditParams,
  } from "./edit-params";
  import {
    autoCorrectPhoto,
    editPhoto,
    evaluateCurvature,
    suggestCorners,
    type AutoCorrectResult,
    type CurvatureScore,
    type EditedPhoto,
    type EditOptions,
    type MlOrientationRequest,
    type SuggestCornersResult,
  } from "./capture";
  import { setEditState } from "./store";
  import { loadGpsEnabled, loadMlSettings, type MlMode, type MlSettings } from "./settings";
  import { DEWARP_MODEL_ID, listModels, type ModelInfo } from "./models";
  import { isDewarpInstalled } from "./models-download";
  import {
    applyCorrectionKeepingDewarp,
    clearDewarpStep,
    dewarpUnavailableReason,
    editOptionsForSave,
    editorCorrectionFromResult,
    formatDewarpUnavailable,
    isDewarpStranded,
    serializeManualCorrection,
    shouldShowDewarpRow,
    withoutDewarpProvenance,
  } from "./editor-correct";
  import { withDewarpProvenance } from "./auto-correct";

  interface Props {
    /** Page id (documents) or item id (photos): the edit-state key. */
    targetId: string;
    /** Native path of the ORIGINAL: every save runs from this file. */
    originalSrcPath: string;
    /** Screen-size preview of the ORIGINAL (null shows a skeleton). */
    originalPreviewSrc: string | null;
    /** Persisted params (store_get_edit_state) or null for a fresh edit. */
    initialParamsJson: string | null;
    /**
     * R7c R3-003: whether an edited file already exists. With params it
     * is just the current edit; without params it is a pre-R7a edit whose
     * file must not be replaced until the user makes a gesture.
     */
    hasEditedFile?: boolean;
    /** Stored `files.filter` of the edited file (documents only). */
    storedFilter?: string;
    /**
     * Show the Original/Enhanced/B&W selector. Document pages
     * only; photos keep the prop off and always use `original`.
     */
    showFilter?: boolean;
    /**
     * Close the overlay («Listo»: everything is already saved). The
     * caller refreshes here: no parent reload happens while the editor
     * is open, so autosaves never unmount the overlay mid-gesture.
     */
    onClose: () => void;
    /**
     * Swipe navigation to the previous/next target (photo of the batch,
     * page of the document). The editor flushes the autosave before
     * leaving; the caller owns neighbor resolution. No-op at the ends.
     * Labels come from the caller (photo vs page wording); they fall
     * back to the move strings when absent.
     */
    onSwipeNavigate?: (direction: SwipeDirection) => void | Promise<void>;
    hasPrev?: boolean;
    hasNext?: boolean;
    prevLabel?: string | null;
    nextLabel?: string | null;
    /** Persist the native edited file (addEdited / registerFile). */
    persistEdited: (editedPath: string, filter: EditFilter) => Promise<void>;
    /** «Restablecer»: drop the edited file + stored params. */
    removeEdited: () => Promise<boolean>;
    /** Injectable for tests; defaults to the native `editPhoto`. */
    editFn?: (src: string, options: EditOptions, gps: boolean) => Promise<EditedPhoto>;
    /** Injectable for tests; defaults to the Settings GPS switch. */
    loadGpsFn?: () => Promise<boolean>;
    /** Injectable for tests; defaults to the native `suggestCorners`. */
    suggestFn?: (path: string) => Promise<SuggestCornersResult>;
    /**
     * T12 A injectables for tests. Defaults hit the native bridge:
     * the full auto-correct, the curvature gate, the ml settings and
     * the model catalog.
     */
    autoCorrectFn?: (
      path: string,
      jobKey: string,
      ml?: MlOrientationRequest,
    ) => Promise<AutoCorrectResult>;
    curvatureFn?: (path: string, options?: EditOptions) => Promise<CurvatureScore>;
    loadMlFn?: () => Promise<MlSettings>;
    modelsFn?: () => Promise<ModelInfo[]>;
  }

  let {
    targetId,
    originalSrcPath,
    originalPreviewSrc,
    initialParamsJson,
    hasEditedFile = false,
    storedFilter,
    showFilter = false,
    onClose,
    onSwipeNavigate,
    hasPrev = false,
    hasNext = false,
    prevLabel = null,
    nextLabel = null,
    persistEdited,
    removeEdited,
    editFn = editPhoto,
    loadGpsFn = () => loadGpsEnabled().catch(() => false),
    suggestFn = suggestCorners,
    autoCorrectFn = autoCorrectPhoto,
    curvatureFn = evaluateCurvature,
    loadMlFn = loadMlSettings,
    modelsFn = listModels,
  }: Props = $props();
  const s = currentStrings();

  // The editor instance is recreated on every open, so the persisted
  // params are read once (untrack: later refreshes must not clobber the
  // user's in-progress gestures). A pre-R7a edited file without params
  // (R7c R3-003) opens from the identity edit with the known filter
  // prefilled and a banner, guarded until the first gesture.
  const resolvedInitial = untrack(() =>
    resolveInitialEdit({ initialParamsJson, hasEditedFile, storedFilter }),
  );
  let params = $state<EditParams>(resolvedInitial.params);
  let lastCommitted = untrack(() => serializeEditParams(params));
  let legacyGuard = $state(resolvedInitial.legacy);
  let legacyReplaced = $state(false);
  let showLegacyBanner = $derived(resolvedInitial.legacy && !legacyReplaced);

  let saveStatus = $state<AutosaveStatus>("idle");
  let resetFailed = $state(false);
  let resetting = $state(false);

  const saver = new EditAutosaver<EditParams>(
    {
      run: async (snapshot) => {
        // No parent refresh here: the caller reloads on close, so the
        // overlay (and its in-progress gestures) survives every save.
        // T12 R3-02/R3-04: the effective mode travels only with an
        // available dewarp request (wire-only, never stored); a
        // stranded marker strips out so the geometric edit still saves
        // instead of rejecting the whole edit.
        const stranded = snapshot.dewarp != null && !dewarpReady;
        const options = editOptionsForSave(snapshot, showFilter, mlMode, dewarpReady);
        if (stranded) {
          const t = stringsFor(getLang());
          dewarpError = formatDewarpUnavailable(
            t.flattenUnavailable,
            dewarpUnavailableReason(mlMode, dewarpModel) === "mode"
              ? t.flattenNeedAdvanced
              : t.flattenModelMissing,
          );
        }
        const gps = await loadGpsFn().catch(() => false);
        const result = await editFn(originalSrcPath, options, gps);
        await persistEdited(result.path, snapshot.filter);
        // T12 R3-04: the confirmed provenance lands only after the
        // save succeeded; a stranded skip drops the claim (the stored
        // file is geometric) while the marker stays for the row.
        let stored = serializeEditParams(snapshot);
        if (snapshot.dewarp != null && !stranded) {
          stored = withDewarpProvenance(stored, { ...snapshot.dewarp, gateScore });
        } else if (stranded) {
          stored = serializeEditParams(withoutDewarpProvenance(snapshot));
        }
        await setEditState(targetId, stored);
        lastCommitted = serializeEditParams(snapshot);
        // The first committed save replaces any pre-R7a edit (R7c R3-003).
        legacyReplaced = true;
        legacyGuard = false;
      },
      onStatus: (status) => {
        saveStatus = status;
        if (status !== "error") resetFailed = false;
      },
    },
    { debounceMs: AUTOSAVE_DEBOUNCE_MS },
  );

  function snapshot(): EditParams {
    return {
      ...params,
      crop: { ...params.crop },
      quad: params.quad.map((p) => ({ ...p })) as [Point, Point, Point, Point],
    };
  }

  /** A real edit gesture lifts the pre-R7a guard (R7c R3-003). */
  function markGesture(): void {
    legacyGuard = false;
  }

  /** Commit when the finished gesture actually changed the output. */
  function scheduleSave(): void {
    // A pre-R7a edited file is never replaced by browsing (notably mode
    // switches): only a value-changing gesture commits the first save.
    if (legacyGuard) return;
    if (params.mode === "perspective" && !isUsableQuad(params.quad)) return;
    const next = snapshot();
    if (serializeEditParams(next) === lastCommitted) return;
    saver.request(next);
  }

  function retrySave(): void {
    if (saver.status === "error") saver.retry();
    else if (resetFailed) void resetAll();
  }

  async function resetAll(): Promise<void> {
    if (resetting) return;
    // A confirmed reset always disarms (success or failure).
    resetArmed = false;
    if (resetTimer !== null) {
      clearTimeout(resetTimer);
      resetTimer = null;
    }
    resetting = true;
    resetFailed = false;
    try {
      saver.cancel();
      dragged = null;
      cropDrag = null;
      rulerDrag = null;
      await removeEdited();
      params = emptyEditParams();
      candidateNotice = null;
      dewarpError = null;
      if (dewarpReady) void refreshCurvature();
      fromSuggestion = false;
      userDragged = false;
      lastCommitted = serializeEditParams(params);
      // «Restablecer» drops any pre-R7a edit too (R7c R3-003).
      legacyReplaced = true;
      legacyGuard = false;
      saveStatus = "idle";
      // No parent refresh: the caller reloads on close, so the overlay
      // stays open and the user keeps editing from the original.
    } catch {
      resetFailed = true;
      saveStatus = "error";
    } finally {
      resetting = false;
    }
  }

  /** I4 S12 (07 `s-editor` «Restablecer»): two steps — the first tap
   * arms («¿Seguro? Tocá de nuevo», 5 s), the second resets. Guards
   * the live gestures (`resetting || correcting`) like the button. */
  let resetArmed = $state(false);
  let resetTimer: ReturnType<typeof setTimeout> | null = null;

  function requestReset(): void {
    if (resetting || correcting || closing) return;
    if (!resetArmed) {
      resetArmed = true;
      if (resetTimer !== null) clearTimeout(resetTimer);
      resetTimer = setTimeout(() => {
        resetArmed = false;
        resetTimer = null;
      }, 5000);
      return;
    }
    void resetAll();
  }

  let closing = $state(false);

  // T15 S6-S7: the editor owns a history entry like the viewer, so the
  // Android system back closes the editor (draining the autosave first)
  // instead of popping the underlying route and dropping the pending
  // save. «Listo» drains then pops that entry without a double close;
  // a failed drain keeps the editor open with its error in both paths.
  // An app pause (hidden) drains the pending save without closing.
  let overlay: OverlayController | null = null;

  $effect(() => {
    return untrack(() => {
      const history = window.history;
      const controller = new OverlayController(
        {
          pushState: (state: unknown, title: string, url?: string): void => {
            history.pushState(state, title, url);
          },
          replaceState: (state: unknown, title: string, url?: string): void => {
            history.replaceState(state, title, url);
          },
          back: (): void => {
            history.back();
          },
          peekState: (): unknown => history.state,
        },
        {
          marker: { editor: true },
          isOwnState: isEditorState,
          // Viewer→editor handoff: replace the viewer entry so one
          // back closes the editor to the item (no dead press).
          replaceWhen: isViewerState,
          onClose: () => onClose(),
          drain: () => saver.drain(),
        },
      );
      overlay = controller;
      controller.mount();
      const onPopstate = (): void => {
        void controller.handlePopstate();
      };
      window.addEventListener("popstate", onPopstate);
      const unbindHide = bindDrainOnHide(document, saver);
      return () => {
        window.removeEventListener("popstate", onPopstate);
        unbindHide();
        if (overlay === controller) overlay = null;
      };
    });
  });

  async function close(): Promise<void> {
    if (resetting || closing) return;
    closing = true;
    try {
      // R7c R3-002: flush the pending debounced save («Guardando…» shows
      // until done) instead of cancelling it. On error the editor stays
      // open with the banner and the retry button. The controller pops
      // the editor history entry without a double close.
      if (overlay !== null) {
        await overlay.requestClose();
        return;
      }
      if (!(await saver.drain())) return;
      onClose();
    } finally {
      closing = false;
    }
  }

  // ---- T12 A manual «Corregir automáticamente» + B dewarp ---------
  // The button runs the full native auto-correct on the ORIGINAL with
  // the user's current settings and loads the result into the editor
  // params (the user still adjusts before «Listo»). Unlike the
  // background job it also accepts the abstain candidate quad (a
  // low-confidence Perspectiva proposal); nothing is saved without
  // this tap and the original is never touched.
  let correcting = $state(false);
  let correctError = $state<string | null>(null);
  let candidateNotice = $state<"low" | "none" | null>(null);

  // T12 B: Advanced-only dewarp state. The toggle + the suggestion
  // chip show only with the UVDoc model installed; the gate is
  // advisory (manual confirm) and «Restablecer» drops the step.
  let mlMode = $state<MlMode>("classic");
  let dewarpModel = $state<{ model: string; version: string; sha256: string } | null>(null);
  let dewarpReady = $state(false);
  let curvedHint = $state<boolean | null>(null);
  let gateScore = $state(0);
  let checkingCurve = $state(false);
  let dewarpBusy = $state(false);
  let dewarpError = $state<string | null>(null);

  // T12 R3-02 stranded marker: the row stays (disabled with the reason
  // and a way to turn the step off) when the params request dewarp but
  // the model or Advanced mode is gone.
  let showDewarpRow = $derived(shouldShowDewarpRow(dewarpReady, params));
  let strandedDewarp = $derived(isDewarpStranded(params, dewarpReady));
  let dewarpReason = $derived(dewarpUnavailableReason(mlMode, dewarpModel));

  $effect(() => {
    void (async () => {
      let mode: MlMode = "classic";
      try {
        mode = (await loadMlFn().catch(() => ({ mode: "classic" as MlMode }))).mode;
      } catch {
        mode = "classic";
      }
      mlMode = mode;
      try {
        const entries = await modelsFn();
        const usable = isDewarpInstalled(entries);
        const entry = entries.find((candidate) => candidate.id === DEWARP_MODEL_ID) ?? null;
        const sha = entry?.files?.[0]?.sha256 ?? "";
        if (usable && entry != null && sha.length > 0) {
          dewarpModel = { model: entry.id, version: entry.version, sha256: sha };
          dewarpReady = mode === "advanced";
        } else {
          dewarpModel = null;
          dewarpReady = false;
        }
      } catch {
        dewarpModel = null;
        dewarpReady = false;
      }
      if (dewarpReady && originalPreviewSrc) void refreshCurvature();
    })();
  });

  /** Advisory gate read on the current derived warp (never throws). */
  async function refreshCurvature(): Promise<void> {
    if (checkingCurve || !dewarpReady || !originalSrcPath) return;
    checkingCurve = true;
    try {
      const options = editParamsToOptions(snapshot(), showFilter);
      const score = await curvatureFn(originalSrcPath, options);
      curvedHint = score.curved;
      gateScore = score.curved ? 1 : 0;
    } catch (failure) {
      // Never throws: a failed gate just clears the hint (and the score
      // behind the next dewarp provenance), loudly in the console.
      console.warn("[PageEditor] curvature gate failed", failure);
      curvedHint = null;
      gateScore = 0;
    } finally {
      checkingCurve = false;
    }
  }

  /** Full auto-correct on the ORIGINAL → editor params (manual tap). */
  async function runCorrection(): Promise<void> {
    if (correcting || resetting || closing) return;
    correcting = true;
    correctError = null;
    candidateNotice = null;
    try {
      const prev = snapshot();
      const ml = await loadMlFn().catch(() => null);
      const native = await autoCorrectFn(originalSrcPath, `${targetId}-editor`, {
        mode: ml?.mode ?? mlMode,
        docOrientation: ml?.docOrientation ?? true,
        pageCorners: ml?.pageCorners ?? true,
        cropLevel: ml?.cropLevel ?? 3,
      });
      const correction = editorCorrectionFromResult(native);
      if (!correction.found || correction.params == null) {
        // No page and no candidate: manual corners, nothing applied.
        candidateNotice = "none";
        return;
      }
      // T12 R3-03: the correction never carries the dewarp step, so an
      // existing choice survives loading the result (the user disables
      // it via its own row, never silently here).
      params = applyCorrectionKeepingDewarp(
        prev,
        parseEditParams(serializeManualCorrection(correction.params, native)),
      );
      fromSuggestion = false;
      userDragged = true;
      suggestTried = true;
      candidateNotice = correction.lowConfidence ? "low" : null;
      markGesture();
      scheduleSave();
      if (dewarpReady) void refreshCurvature();
    } catch (failure) {
      correctError = friendlyBackendError(failure, getLang());
    } finally {
      correcting = false;
    }
  }

  /** Reversible dewarp step: on/off, then the autosave re-encodes. */
  async function toggleDewarp(): Promise<void> {
    if (dewarpBusy || resetting || correcting) return;
    const turningOff = params.dewarp != null;
    // T12 R3-02: turning a stranded step OFF always recovers (no model
    // needed); turning ON still needs Advanced mode + the model.
    if (!turningOff && (!dewarpReady || dewarpModel == null)) return;
    dewarpBusy = true;
    dewarpError = null;
    try {
      if (turningOff) {
        // T12 R3-04: dropping the step drops its confirmed claim too.
        params = clearDewarpStep(params);
      } else if (dewarpModel != null) {
        params.dewarp = { ...dewarpModel };
        // T12 R3-04: confirmation lands on the save, not on the tap.
        params = withoutDewarpProvenance(params);
      }
      markGesture();
      scheduleSave();
    } catch (failure) {
      dewarpError = friendlyBackendError(failure, getLang());
    } finally {
      dewarpBusy = false;
    }
  }

  // ---- swipe navigation (photos: batch neighbor, documents: page) ---
  let swipeStart = $state<{ x: number; y: number; id: number } | null>(null);

  /** Flush the pending autosave, then leave for the neighbor target. */
  async function swipeGo(direction: SwipeDirection): Promise<void> {
    if (resetting || closing) return;
    if (!(await saver.drain())) return;
    await onSwipeNavigate?.(direction);
  }

  function onNavTouchStart(event: TouchEvent): void {
    if (resetting || closing || event.touches.length !== 1) {
      swipeStart = null;
      return;
    }
    // Editing gestures own their targets: buttons (crop/quad handles,
    // mode switch, filters, rotate, ruler via its slider), the crop body
    // and text inputs never start a navigation swipe.
    const target = event.target as Element | null;
    if (
      target instanceof Element &&
      target.closest("button,a,.ruler,.seg,.chips,.crop-body,input,select,textarea") !== null
    ) {
      swipeStart = null;
      return;
    }
    const touch = event.touches[0];
    swipeStart = { x: touch.clientX, y: touch.clientY, id: touch.identifier };
  }

  async function onNavTouchEnd(event: TouchEvent): Promise<void> {
    const end = event.changedTouches[0];
    const start = swipeStart;
    swipeStart = null;
    if (!start || !end || end.identifier !== start.id) return;
    // A crop/quad/dial gesture that activated mid-touch owns it.
    if (cropDrag !== null || dragged !== null || rulerDrag !== null) return;
    if (resetting || closing) return;
    const direction = classifySwipe({
      dx: end.clientX - start.x,
      dy: end.clientY - start.y,
      width: stageEl?.clientWidth ?? 0,
    });
    if (direction === null) return;
    if (direction === -1 && !hasPrev) return;
    if (direction === 1 && !hasNext) return;
    await swipeGo(direction);
  }

  // ---- rotation-fit stage -------------------------------------------
  let stageEl: HTMLDivElement | null = $state(null);
  let stageSize = $state({ width: 0, height: 0 });
  let naturalSize = $state<FrameSize | null>(null);

  function measureStage(): void {
    if (!stageEl) return;
    const rect = stageEl.getBoundingClientRect();
    if (rect.width > 0 && rect.height > 0) {
      stageSize = { width: rect.width, height: rect.height };
    }
  }

  $effect(() => {
    if (stageEl) measureStage();
    window.addEventListener("resize", measureStage);
    return () => window.removeEventListener("resize", measureStage);
  });

  function onImageLoad(event: Event): void {
    const img = event.currentTarget as HTMLImageElement | null;
    if (img && img.naturalWidth > 0 && img.naturalHeight > 0) {
      naturalSize = { width: img.naturalWidth, height: img.naturalHeight };
    }
    measureStage();
  }

  let fitted = $derived(
    naturalSize && stageSize.width > 0 && stageSize.height > 0
      ? containFit(naturalSize.width, naturalSize.height, stageSize.width, stageSize.height)
      : null,
  );
  let totalRotation = $derived(params.quarterTurns * 90 + params.straighten);
  let fitScale = $derived(
    fitted && fitted.width > 0
      ? rotationFitScale(fitted.width, fitted.height, stageSize.width, stageSize.height, totalRotation)
      : 1,
  );
  let invScale = $derived(1 / (fitScale || 1));
  let editedNow = $derived(hasEdits(params));

  function stageCenter(): { x: number; y: number } | null {
    if (!stageEl) return null;
    const rect = stageEl.getBoundingClientRect();
    if (rect.width <= 0 || rect.height <= 0) return null;
    return { x: rect.left + rect.width / 2, y: rect.top + rect.height / 2 };
  }

  function clientToImage(event: PointerEvent): { x: number; y: number } | null {
    const center = stageCenter();
    if (!center || !fitted || fitted.width <= 0) return null;
    return clientPointToImageNorm(
      event.clientX,
      event.clientY,
      center.x,
      center.y,
      fitted.width,
      fitted.height,
      totalRotation,
      fitScale,
    );
  }

  // ---- crop ----------------------------------------------------------
  interface CropDrag {
    handle: CropHandle;
    startClientX: number;
    startClientY: number;
    startRect: Rect;
    pointerId: number;
    changed: boolean;
  }
  let cropDrag = $state<CropDrag | null>(null);

  function onCropHandleDown(handle: CropHandle, event: PointerEvent): void {
    if (resetting || !originalPreviewSrc || !fitted) return;
    event.preventDefault();
    event.stopPropagation();
    cropDrag = {
      handle,
      startClientX: event.clientX,
      startClientY: event.clientY,
      startRect: { ...params.crop },
      pointerId: event.pointerId,
      changed: false,
    };
    try {
      (event.currentTarget as HTMLElement)?.setPointerCapture?.(event.pointerId);
    } catch {
      // Pointer capture is best-effort (mouse vs touch).
    }
  }

  function onCropMove(event: PointerEvent): void {
    if (!cropDrag || event.pointerId !== cropDrag.pointerId || !fitted) return;
    const delta = clientDeltaToImageDelta(
      event.clientX - cropDrag.startClientX,
      event.clientY - cropDrag.startClientY,
      totalRotation,
      fitScale,
      fitted.width,
      fitted.height,
    );
    const next = dragCropRect(cropDrag.startRect, cropDrag.handle, delta.dx, delta.dy);
    const start = cropDrag.startRect;
    const changed =
      next.x !== start.x ||
      next.y !== start.y ||
      next.width !== start.width ||
      next.height !== start.height;
    if (changed) {
      params.crop = next;
      // A tap without travel leaves the rect untouched, so no crop
      // is sent: rectangle mode with no changes stays legacy-clean.
      params.useCrop = true;
      cropDrag.changed = true;
    }
  }

  function onCropUp(event: PointerEvent): void {
    if (cropDrag && event.pointerId === cropDrag.pointerId) {
      const changed = cropDrag.changed;
      cropDrag = null;
      if (changed) {
        markGesture();
        scheduleSave();
      }
    }
  }

  // ---- perspective ---------------------------------------------------
  let fromSuggestion = $state(false);
  let suggesting = $state(false);
  let suggestTried = $state(false);
  let dragged = $state<number | null>(null);
  let userDragged = $state(false);

  async function runSuggestion(): Promise<void> {
    // A stored edit already pins the handles; the suggestion only
    // preloads first-time edits and never auto-saves.
    if (suggestTried || initialParamsJson !== null || !originalSrcPath) return;
    suggestTried = true;
    suggesting = true;
    try {
      const result = await suggestFn(originalSrcPath);
      const suggestion = result?.quad ? pointsFromEditQuad(result.quad) : null;
      const resolved = resolveInitialPerspectiveQuad({ priorQuad: null, suggestion });
      if (!userDragged && resolved.fromSuggestion) {
        params.quad = resolved.quad;
        fromSuggestion = true;
      }
    } catch {
      // Offline or native missing: stay on the inset default.
    } finally {
      suggesting = false;
    }
  }

  $effect(() => {
    if (initialParamsJson === null && !suggestTried && originalSrcPath) {
      void runSuggestion();
    }
  });

  function enterPerspective(): void {
    if (!originalPreviewSrc) return;
    params.mode = "perspective";
    if (!userDragged && !suggestTried && initialParamsJson === null && originalSrcPath) {
      void runSuggestion();
    }
    scheduleSave();
  }

  function selectRectangle(): void {
    params.mode = "rectangle";
    scheduleSave();
  }

  function onQuadHandleDown(index: number, event: PointerEvent): void {
    if (resetting) return;
    event.preventDefault();
    userDragged = true;
    fromSuggestion = false;
    dragged = index;
    try {
      (event.currentTarget as HTMLElement)?.setPointerCapture?.(event.pointerId);
    } catch {
      // Pointer capture is best-effort (mouse vs touch).
    }
    const p = clientToImage(event);
    if (p) {
      const next = [...params.quad] as [Point, Point, Point, Point];
      next[index] = clampQuadPoint(p);
      params.quad = next;
    }
  }

  function onQuadMove(index: number, event: PointerEvent): void {
    if (dragged !== index) return;
    const p = clientToImage(event);
    if (p) {
      const next = [...params.quad] as [Point, Point, Point, Point];
      next[index] = clampQuadPoint(p);
      params.quad = next;
    }
  }

  function onQuadUp(index: number): void {
    if (dragged === index) {
      dragged = null;
      markGesture();
      scheduleSave();
    }
  }

  // ---- straighten ruler ----------------------------------------------
  interface RulerDrag {
    x0: number;
    a0: number;
    pointerId: number;
  }
  let rulerDrag = $state<RulerDrag | null>(null);

  const RULER_TICKS: number[] = Array.from({ length: 61 }, (_, i) => -15 + i * 0.5);

  function onRulerDown(event: PointerEvent): void {
    if (resetting || !originalPreviewSrc) return;
    event.preventDefault();
    rulerDrag = { x0: event.clientX, a0: params.straighten, pointerId: event.pointerId };
    try {
      (event.currentTarget as HTMLElement)?.setPointerCapture?.(event.pointerId);
    } catch {
      // Pointer capture is best-effort (mouse vs touch).
    }
  }

  function onRulerMove(event: PointerEvent): void {
    if (!rulerDrag || event.pointerId !== rulerDrag.pointerId) return;
    params.straighten = angleFromDrag(rulerDrag.a0, event.clientX - rulerDrag.x0, PX_PER_DEGREE);
  }

  function onRulerUp(event: PointerEvent): void {
    if (!rulerDrag || event.pointerId !== rulerDrag.pointerId) return;
    rulerDrag = null;
    // Encaje al centro: release inside ±0.5° snaps back to 0.
    params.straighten = snapStraightenAngle(params.straighten);
    markGesture();
    scheduleSave();
  }

  function onRulerKeyDown(event: KeyboardEvent): void {
    if (resetting || !originalPreviewSrc) return;
    const step = event.shiftKey ? 2 : 0.5;
    let next: number | null = null;
    if (event.key === "ArrowLeft") next = params.straighten - step;
    else if (event.key === "ArrowRight") next = params.straighten + step;
    else if (event.key === "Home") next = 0;
    if (next === null) return;
    event.preventDefault();
    params.straighten = clampStraightenAngle(Math.round(next * 2) / 2);
    markGesture();
    scheduleSave();
  }

  function rotateLeft(): void {
    params.quarterTurns = ((params.quarterTurns + 3) % 4) as 0 | 1 | 2 | 3;
    markGesture();
    scheduleSave();
  }

  function rotateRight(): void {
    params.quarterTurns = ((params.quarterTurns + 1) % 4) as 0 | 1 | 2 | 3;
    markGesture();
    scheduleSave();
  }

  function quadPointsAttr(): string {
    return params.quad.map((p) => `${(p.x * 100).toFixed(2)},${(p.y * 100).toFixed(2)}`).join(" ");
  }

  let quadOk = $derived(isUsableQuad(params.quad));

  const CROP_HANDLES: CropHandle[] = ["nw", "ne", "sw", "se", "n", "s", "e", "w"];
</script>

<div
  class="editor-overlay"
  role="dialog"
  aria-modal="true"
  aria-label={s.editPage}
  tabindex={-1}
  ontouchstart={onNavTouchStart}
  ontouchend={(event) => void onNavTouchEnd(event)}
  ontouchcancel={() => (swipeStart = null)}
>
  <header class="editor-bar">
    {#if hasPrev}
      <button
        type="button"
        class="icon-btn ed-nav"
        onclick={() => void swipeGo(-1)}
        disabled={resetting || closing}
        aria-label={prevLabel ?? s.moveUp}
      >
        <Icon name="back" />
      </button>
    {/if}
    <div class="editor-title">
      <strong>{s.editPage}</strong>
      <small>{s.originalKept}</small>
    </div>
    {#if hasNext}
      <button
        type="button"
        class="icon-btn ed-nav flip"
        onclick={() => void swipeGo(1)}
        disabled={resetting || closing}
        aria-label={nextLabel ?? s.moveDown}
      >
        <Icon name="back" />
      </button>
    {/if}
    <button
      type="button"
      class="btn btn-primary done-btn"
      onclick={() => void close()}
      disabled={resetting || closing}
    >
      {s.done}
    </button>
  </header>

  {#if showLegacyBanner}
    <div class="banner banner-warning" role="status">
      <Icon name="warning" size={18} /><span>{s.legacyEditBanner}</span>
    </div>
  {/if}

  {#if originalPreviewSrc}
    <div class="seg" role="group" aria-label={s.editMode}>
      <button
        type="button"
        disabled={resetting}
        aria-pressed={params.mode === "rectangle"}
        onclick={selectRectangle}>{s.editModeRect}</button
      >
      <button
        type="button"
        disabled={resetting}
        aria-pressed={params.mode === "perspective"}
        onclick={enterPerspective}>{s.editModePersp}</button
      >
    </div>
    <div
      class="ed-stage"
      class:dragging={cropDrag !== null || dragged !== null || rulerDrag !== null}
      bind:this={stageEl}
    >
      {#if fitted && fitted.width > 0}
        <div
          class="ed-frame"
          style={`width:${fitted.width.toFixed(1)}px;height:${fitted.height.toFixed(1)}px;transform:rotate(${totalRotation.toFixed(2)}deg) scale(${fitScale.toFixed(4)});--inv:${invScale.toFixed(4)};`}
        >
          <img
            src={originalPreviewSrc}
            alt=""
            draggable="false"
            onload={onImageLoad}
            class:filter-enhanced={showFilter && params.filter === "enhanced"}
            class:filter-bw={showFilter && params.filter === "bw"}
          />
          {#if params.mode === "rectangle"}
            {@const box = clampCropRect(params.crop)}
            <div
              class="shade"
              style={`left:0;top:0;width:100%;height:${(box.y * 100).toFixed(2)}%;`}
              aria-hidden="true"
            ></div>
            <div
              class="shade"
              style={`left:0;top:${((box.y + box.height) * 100).toFixed(2)}%;width:100%;bottom:0;`}
              aria-hidden="true"
            ></div>
            <div
              class="shade"
              style={`left:0;top:${(box.y * 100).toFixed(2)}%;width:${(box.x * 100).toFixed(2)}%;height:${(box.height * 100).toFixed(2)}%;`}
              aria-hidden="true"
            ></div>
            <div
              class="shade"
              style={`left:${((box.x + box.width) * 100).toFixed(2)}%;top:${(box.y * 100).toFixed(2)}%;right:0;height:${(box.height * 100).toFixed(2)}%;`}
              aria-hidden="true"
            ></div>
            <div
              class="crop"
              style={`left:${(box.x * 100).toFixed(2)}%;top:${(box.y * 100).toFixed(2)}%;width:${(box.width * 100).toFixed(2)}%;height:${(box.height * 100).toFixed(2)}%;`}
            >
              <div
                class="crop-body"
                role="presentation"
                onpointerdown={(event) => onCropHandleDown("move", event)}
                onpointermove={onCropMove}
                onpointerup={onCropUp}
                onpointercancel={onCropUp}
              ></div>
              <div class="grid" aria-hidden="true"></div>
              {#each CROP_HANDLES as handle (handle)}
                <button
                  type="button"
                  class="h"
                  class:edge={handle === "n" || handle === "s" || handle === "e" || handle === "w"}
                  data-h={handle}
                  disabled={resetting}
                  aria-label={s.cropHint}
                  onpointerdown={(event) => onCropHandleDown(handle, event)}
                  onpointermove={onCropMove}
                  onpointerup={onCropUp}
                  onpointercancel={onCropUp}
                ><i aria-hidden="true"></i></button>
              {/each}
            </div>
          {:else}
            <svg class="persp" viewBox="0 0 100 100" preserveAspectRatio="none" aria-hidden="true">
              <polygon points={quadPointsAttr()} vector-effect="non-scaling-stroke" />
            </svg>
            {#each params.quad as corner, i (i)}
              <button
                type="button"
                class="pp"
                class:dragged={dragged === i}
                style={`left: ${(corner.x * 100).toFixed(2)}%; top: ${(corner.y * 100).toFixed(2)}%;`}
                disabled={resetting}
                aria-label={`E${i + 1} ${(corner.x * 100).toFixed(0)}%, ${(corner.y * 100).toFixed(0)}%`}
                onpointerdown={(event) => onQuadHandleDown(i, event)}
                onpointermove={(event) => onQuadMove(i, event)}
                onpointerup={() => onQuadUp(i)}
                onpointercancel={() => onQuadUp(i)}
              ><i aria-hidden="true"></i></button>
            {/each}
          {/if}
        </div>
      {:else}
        <img
          src={originalPreviewSrc}
          alt=""
          draggable="false"
          onload={onImageLoad}
          class="ed-measure"
          aria-hidden="true"
        />
      {/if}
      {#if dragged !== null && originalPreviewSrc}
        {@const loupeCorner = params.quad[dragged]}
        <!-- I4 S12 (07 `s-editor` loupe): parked on the opposite side
          of the dragged handle so it never covers it. -->
        <div
          class="loupe"
          class:right={loupeCorner.x <= 0.5}
          style={`
            background-image: url("${originalPreviewSrc}");
            background-position: ${(loupeCorner.x * 100).toFixed(1)}% ${(loupeCorner.y * 100).toFixed(1)}%;
          `}
          aria-hidden="true"
        ><span class="loupe-tx">x {(loupeCorner.x * 100).toFixed(0)} · y {(loupeCorner.y * 100).toFixed(0)}</span></div>
      {/if}
      {#if params.mode === "rectangle"}
        <p class="ed-hint">{s.cropHint}</p>
      {:else if suggesting}
        <p class="ed-hint" role="status">{s.suggestingCorners}</p>
      {:else if fromSuggestion}
        <p class="ed-hint" role="status">{s.cornersSuggested}</p>
      {:else}
        <p class="ed-hint">{s.quadHint}</p>
      {/if}
    </div>
  {:else}
    <div class="ed-stage ed-empty">
      <div class="skeleton" aria-hidden="true"></div>
      <p class="loading" role="status">{s.previewLoading}</p>
    </div>
  {/if}

  {#if params.mode === "perspective" && originalPreviewSrc && !quadOk}
    <p class="form-error" role="alert">{s.quadInvalid}</p>
  {/if}

  {#if candidateNotice === "low"}
    <div class="banner banner-warning" role="status">
      <Icon name="warning" size={18} /><span>{s.lowConfidenceCorners}</span>
    </div>
  {:else if candidateNotice === "none"}
    <div class="banner banner-warning" role="status">
      <Icon name="info" size={18} /><span>{s.noPageFound}</span>
    </div>
  {/if}

  {#if correctError}
    <div class="banner banner-danger" role="alert">
      <Icon name="warning" size={18} /><span>{correctError}</span>
      <button type="button" class="retry-btn" onclick={() => void runCorrection()}>{s.retry}</button>
    </div>
  {/if}

  <div class="ruler-block">
    <div class="ruler-head">
      <span id="ruler-label">{s.straighten}</span>
      <output for="ruler" class:snap={params.straighten === 0} aria-live="polite"
        >{formatStraightenAngle(params.straighten)}</output
      >
    </div>
    <div
      id="ruler"
      class="ruler"
      class:disabled={!originalPreviewSrc}
      role="slider"
      tabindex={originalPreviewSrc ? 0 : -1}
      aria-labelledby="ruler-label"
      aria-valuemin={STRAIGHTEN_MIN}
      aria-valuemax={STRAIGHTEN_MAX}
      aria-valuenow={params.straighten}
      aria-valuetext={`${formatStraightenAngle(params.straighten)}`}
      aria-disabled={!originalPreviewSrc || resetting ? "true" : undefined}
      onpointerdown={onRulerDown}
      onpointermove={onRulerMove}
      onpointerup={onRulerUp}
      onpointercancel={onRulerUp}
      onkeydown={onRulerKeyDown}
    >
      <div
        class="ticks"
        style={`transform:${rulerTicksTransform(params.straighten, PX_PER_DEGREE)};`}
        aria-hidden="true"
      >
        {#each RULER_TICKS as tick (tick)}
          {@const major = tick % 2 === 0}
          {@const zero = tick === 0}
          <span class="tick" class:major class:zero>
            <i></i>
            {#if tick % 5 === 0}<em>{tick}°</em>{/if}
          </span>
        {/each}
      </div>
      <span class="needle" aria-hidden="true"></span>
    </div>
  </div>

  <div class="rot-row">
    <button
      type="button"
      class="rot-btn"
      disabled={resetting}
      onclick={rotateLeft}
      aria-label={s.rotateLeft}
      title={s.rotateLeft}
    >
      <Icon name="rotate-left" size={20} /><span>{s.rotateLeftShort}</span>
    </button>
    <button
      type="button"
      class="rot-btn"
      disabled={resetting}
      onclick={rotateRight}
      aria-label={s.rotateRight}
      title={s.rotateRight}
    >
      <span>{s.rotateRightShort}</span><Icon name="rotate-right" size={20} />
    </button>
  </div>

  {#if showDewarpRow}
    <div class="dewarp-row">
      <button
        type="button"
        class="rot-btn"
        class:on={params.dewarp != null}
        disabled={resetting || dewarpBusy || correcting}
        aria-pressed={params.dewarp != null}
        onclick={() => void toggleDewarp()}
        title={s.flattenPageHelp}
      >
        <span>{s.flattenPage}</span>
      </button>
      {#if strandedDewarp}
        <p class="curved-chip" role="status">
          <Icon name="info" size={16} /><span
            >{formatDewarpUnavailable(
              s.flattenUnavailable,
              dewarpReason === "mode" ? s.flattenNeedAdvanced : s.flattenModelMissing,
            )}</span
          >
        </p>
      {:else if curvedHint === true}
        <p class="curved-chip" role="status">
          <Icon name="info" size={16} /><span>{s.curvedPageDetected}</span>
        </p>
      {/if}
    </div>
    {#if dewarpError}
      <div class="banner banner-danger" role="alert">
        <Icon name="warning" size={18} /><span>{dewarpError}</span>
      </div>
    {/if}
  {/if}

  {#if showFilter}
    <div class="chips" role="group" aria-label={s.filterLabel}>
      <button
        type="button"
        disabled={resetting}
        aria-pressed={params.filter === "original"}
        onclick={() => { params.filter = "original"; markGesture(); scheduleSave(); }}>{s.filterOriginal}</button
      >
      <button
        type="button"
        disabled={resetting}
        aria-pressed={params.filter === "enhanced"}
        onclick={() => { params.filter = "enhanced"; markGesture(); scheduleSave(); }}>{s.filterEnhanced}</button
      >
      <button
        type="button"
        disabled={resetting}
        aria-pressed={params.filter === "bw"}
        onclick={() => { params.filter = "bw"; markGesture(); scheduleSave(); }}>{s.filterBw}</button
      >
    </div>
  {/if}

  {#if saveStatus === "saving"}
    <p class="save-state" role="status">{s.savingEdit}</p>
  {:else if saveStatus === "saved" && editedNow}
    <p class="save-state saved" role="status">{s.savedEdit}</p>
  {:else if saveStatus === "error"}
    <div class="banner banner-danger save-error" role="alert">
      <Icon name="warning" size={18} /><span>{s.saveEditError}</span>
      <button type="button" class="retry-btn" onclick={retrySave}>{s.retry}</button>
    </div>
  {/if}

  <div class="edit-foot">
    <button
      type="button"
      class="btn btn-secondary correct-btn"
      disabled={resetting || correcting || closing}
      onclick={() => void runCorrection()}
    >
      {correcting ? s.autoCorrecting : s.recorrect}
    </button>
    <button type="button" class="btn btn-ghost reset-btn" disabled={resetting || correcting} onclick={requestReset}>
      {resetArmed ? s.resetEditArmed : s.resetEdit}
    </button>
  </div>
</div>

<style>
  /* ---- true full-screen overlay: covers the whole screen, including the
     underlying TopBar/back/title; safe areas keep clear of the status bar
     and the 3-button nav bar. ---- */
  .editor-overlay {
    position: fixed;
    inset: 0;
    z-index: 60;
    display: flex;
    flex-direction: column;
    gap: var(--sp-2);
    background: var(--bg);
    padding-top: max(var(--sp-2), env(safe-area-inset-top, 0px));
    padding-inline: max(
      var(--sp-3),
      env(safe-area-inset-left, 0px),
      env(safe-area-inset-right, 0px)
    );
    padding-bottom: max(var(--sp-3), env(safe-area-inset-bottom, 0px));
    overflow-y: auto;
    overscroll-behavior: contain;
  }

  .editor-bar {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: var(--sp-2);
    min-height: var(--touch-min);
  }

  .editor-title {
    display: flex;
    flex-direction: column;
    gap: 2px;
    min-width: 0;
    flex: 1;
  }

  /* Swipe navigation between photos/pages: the next chevron reuses
     the row pattern (back icon rotated 180°). */
  .ed-nav.flip > :global(svg) {
    transform: rotate(180deg);
  }

  .editor-title strong {
    font-size: var(--fs-md);
  }

  .editor-title small {
    font-size: var(--fs-xs);
    color: var(--muted);
  }

  .done-btn {
    flex: none;
    min-height: var(--touch-min);
    min-width: 96px;
    padding-inline: var(--sp-4);
  }

  /* ---- mode segmented, full width ---- */
  .seg {
    display: flex;
    background: var(--ambient);
    border: 1px solid var(--hair);
    border-radius: var(--rfull);
    padding: 4px;
    gap: 4px;
  }

  .seg button {
    flex: 1;
    min-width: 0;
    border: 0;
    border-radius: var(--rfull);
    background: transparent;
    color: var(--muted);
    min-height: var(--touch-min);
    font-size: var(--fs-base);
    font-weight: 600;
    cursor: pointer;
    padding: var(--sp-2);
    white-space: nowrap;
  }

  .seg button[aria-pressed="true"] {
    background: var(--accent-soft);
    color: var(--text);
    box-shadow: 0 0 0 1px rgba(154, 164, 199, 0.35) inset;
  }

  /* ---- stage: fixed height so rotating never moves the layout; the
     image + overlays share one centered frame with rotate+scale so the
     whole rotated image fits (contain) and handles stay on the image. ---- */
  .ed-stage {
    position: relative;
    border-radius: var(--r10);
    overflow: hidden;
    background: #101319;
    border: 1px solid var(--hair);
    touch-action: none;
    display: grid;
    place-items: center;
    height: clamp(260px, 40dvh, 400px);
    flex: none;
  }

  .ed-frame {
    position: relative;
    flex: none;
    transform-origin: center center;
  }

  .ed-frame img {
    display: block;
    width: 100%;
    height: 100%;
    pointer-events: none;
    user-select: none;
  }

  .ed-frame img.filter-enhanced {
    filter: contrast(1.12) saturate(1.18) brightness(1.05);
  }

  .ed-frame img.filter-bw {
    filter: grayscale(1) contrast(1.1) brightness(1.03);
  }

  /* Hidden measuring image: natural size without showing the unrotated
     picture before the fitted frame mounts. */
  .ed-measure {
    position: absolute;
    width: 1px;
    height: 1px;
    opacity: 0;
    pointer-events: none;
  }

  .ed-empty {
    display: grid;
    gap: var(--sp-2);
    padding: var(--sp-4);
    align-content: center;
  }

  .ed-empty .skeleton {
    min-height: 160px;
  }

  .ed-empty .loading {
    text-align: center;
  }

  .shade {
    position: absolute;
    background: rgba(4, 5, 8, 0.62);
    pointer-events: none;
  }

  .crop {
    position: absolute;
    border: 2px solid var(--accent);
    border-radius: 2px;
    box-shadow: 0 0 0 1px rgba(7, 8, 12, 0.6);
    touch-action: none;
  }

  .crop-body {
    position: absolute;
    inset: 0;
    touch-action: none;
    cursor: grab;
  }

  .crop .grid {
    position: absolute;
    inset: 0;
    opacity: 0;
    transition: opacity var(--dur-fast);
    pointer-events: none;
    background:
      linear-gradient(rgba(178, 187, 216, 0.55) 1px, transparent 1px),
      linear-gradient(90deg, rgba(178, 187, 216, 0.55) 1px, transparent 1px);
    background-size: 33.34% 33.34%;
  }

  .ed-stage.dragging .crop .grid {
    opacity: 1;
  }

  /* Handles counter-scale with --inv (set on the frame) so the hit
     area stays 48 px even when the frame shrinks to fit a rotation. */
  .h {
    position: absolute;
    width: var(--touch-min);
    height: var(--touch-min);
    display: flex;
    align-items: center;
    justify-content: center;
    touch-action: none;
    cursor: grab;
    background: transparent;
    border: 0;
    border-radius: var(--r8);
    padding: 0;
    min-height: var(--touch-min);
    transform: scale(var(--inv, 1));
  }

  .h i {
    width: 18px;
    height: 18px;
    border-radius: 5px;
    background: var(--accent);
    border: 2px solid #07080c;
    box-shadow: 0 0 0 1px var(--accent);
    pointer-events: none;
  }

  .h.edge i {
    border-radius: 9px;
  }

  .h[data-h="nw"] { left: -24px; top: -24px; }
  .h[data-h="ne"] { right: -24px; top: -24px; }
  .h[data-h="sw"] { left: -24px; bottom: -24px; }
  .h[data-h="se"] { right: -24px; bottom: -24px; }
  .h[data-h="n"] { left: 50%; top: -24px; transform: translateX(-50%) scale(var(--inv, 1)); }
  .h[data-h="s"] { left: 50%; bottom: -24px; transform: translateX(-50%) scale(var(--inv, 1)); }
  .h[data-h="w"] { left: -24px; top: 50%; transform: translateY(-50%) scale(var(--inv, 1)); }
  .h[data-h="e"] { right: -24px; top: 50%; transform: translateY(-50%) scale(var(--inv, 1)); }

  .h:hover:not(:disabled) {
    border-color: transparent;
  }

  .persp {
    position: absolute;
    inset: 0;
    width: 100%;
    height: 100%;
    pointer-events: none;
  }

  .persp polygon {
    fill: rgba(154, 164, 199, 0.1);
    stroke: var(--accent);
    stroke-width: 2;
  }

  .pp {
    position: absolute;
    transform: translate(-50%, -50%) scale(var(--inv, 1));
    width: var(--touch-min);
    height: var(--touch-min);
    min-width: var(--touch-min);
    min-height: var(--touch-min);
    display: flex;
    align-items: center;
    justify-content: center;
    background: transparent;
    border: 0;
    border-radius: 50%;
    padding: 0;
    touch-action: none;
    cursor: grab;
  }

  .pp i {
    width: 18px;
    height: 18px;
    border-radius: 50%;
    background: var(--accent);
    border: 2px solid #07080c;
    box-shadow:
      0 0 0 1px var(--accent),
      0 0 0 7px rgba(154, 164, 199, 0.18);
    pointer-events: none;
  }

  .pp.dragged i {
    background: var(--accent-hover);
  }

  .loupe {
    position: absolute;
    left: var(--sp-2);
    top: var(--sp-2);
    width: 104px;
    height: 104px;
    border: 2px solid var(--accent-hover);
    border-radius: 50%;
    background-repeat: no-repeat;
    background-size: 200% 200%;
    background-color: #0a0c11;
    box-shadow: 0 8px 24px rgba(0, 0, 0, 0.5);
    pointer-events: none;
    z-index: 5;
  }

  /* Opposite side of the dragged handle (07 `s-editor` loupe). */
  .loupe.right {
    left: auto;
    right: var(--sp-2);
  }

  .loupe-tx {
    position: absolute;
    left: 0;
    right: 0;
    bottom: 6px;
    text-align: center;
    font-size: var(--fs-xs);
    color: #fff;
    text-shadow: 0 1px 3px #000;
  }

  .ed-hint {
    position: absolute;
    left: 10px;
    bottom: 8px;
    margin: 0;
    font-size: var(--fs-xs);
    color: #f0e7d2;
    background: rgba(7, 8, 12, 0.72);
    padding: 6px 10px;
    border-radius: var(--rfull);
    border: 1px solid rgba(216, 173, 106, 0.5);
    pointer-events: none;
    max-width: calc(100% - 20px);
  }

  /* ---- straighten ruler: the scale slides under a fixed needle ---- */
  .ruler-block {
    display: grid;
    gap: 6px;
  }

  .ruler-head {
    display: flex;
    justify-content: space-between;
    align-items: baseline;
    gap: var(--sp-2);
  }

  .ruler-head span {
    font-size: var(--fs-xs);
    letter-spacing: var(--tracking-caps);
    text-transform: uppercase;
    color: var(--muted);
  }

  .ruler-head output {
    font-size: var(--fs-base);
    font-variant-numeric: tabular-nums;
    color: var(--text);
    font-weight: 600;
  }

  .ruler-head output.snap {
    color: var(--success);
  }

  .ruler {
    position: relative;
    height: 56px;
    background: var(--ambient);
    border: 1px solid var(--hair);
    border-radius: var(--r10);
    overflow: hidden;
    touch-action: none;
    cursor: ew-resize;
  }

  .ruler.disabled {
    opacity: 0.45;
    cursor: default;
  }

  .ticks {
    position: absolute;
    top: 0;
    bottom: 0;
    left: 50%;
    width: max-content;
    display: flex;
    align-items: flex-end;
  }

  .tick {
    flex: none;
    width: 8px;
    text-align: center;
  }

  .tick i {
    display: block;
    width: 2px;
    height: 14px;
    background: #3a4152;
    margin: 0 auto;
    border-radius: 1px;
  }

  .tick.major i {
    height: 24px;
    background: var(--accent);
  }

  .tick.zero i {
    height: 30px;
    background: var(--success);
  }

  .tick em {
    display: block;
    font-style: normal;
    font-size: 9px;
    color: var(--muted);
    padding: 2px 0 5px;
  }

  .needle {
    position: absolute;
    left: 50%;
    top: 6px;
    bottom: 6px;
    width: 2px;
    background: var(--warning);
    transform: translateX(-50%);
  }

  .needle::before {
    content: "";
    position: absolute;
    top: -2px;
    left: 50%;
    transform: translateX(-50%);
    border: 5px solid transparent;
    border-top: 7px solid var(--warning);
  }

  /* ---- rotate: short labels that never wrap ---- */
  .rot-row {
    display: flex;
    gap: 10px;
  }

  .rot-btn {
    flex: 1;
    min-width: 0;
    display: inline-flex;
    align-items: center;
    justify-content: center;
    gap: var(--sp-2);
    min-height: var(--touch-min);
    border-radius: var(--r10);
    border: 1px solid var(--hair);
    background: var(--raised);
    color: var(--text);
    font-size: var(--fs-sm);
    font-weight: 600;
    cursor: pointer;
    padding: var(--sp-2);
    white-space: nowrap;
  }

  .rot-btn:hover:not(:disabled) {
    border-color: var(--accent);
  }

  .rot-btn span {
    overflow: hidden;
    text-overflow: ellipsis;
  }

  /* ---- filters scroll instead of squeezing ---- */
  .chips {
    display: flex;
    gap: var(--sp-2);
    overflow-x: auto;
  }

  .chips button {
    flex: 1 0 auto;
    min-height: var(--touch-min);
    border-radius: var(--rfull);
    border: 1px solid var(--hair);
    background: transparent;
    color: var(--secondary);
    font-size: 13px;
    font-weight: 600;
    cursor: pointer;
    padding: var(--sp-2);
    white-space: nowrap;
  }

  .chips button[aria-pressed="true"] {
    background: var(--accent-soft);
    color: var(--text);
    border-color: var(--accent);
  }

  /* ---- small unobtrusive save state ---- */
  .save-state {
    margin: 0;
    text-align: center;
    font-size: var(--fs-xs);
    color: var(--muted);
    min-height: 20px;
  }

  .save-state.saved {
    color: var(--success);
  }

  .save-error {
    align-items: center;
  }

  .retry-btn {
    margin-left: auto;
    flex: none;
    min-height: var(--touch-min);
    border-radius: var(--r8);
    border: 1px solid currentColor;
    background: transparent;
    color: inherit;
    font-weight: 600;
    padding-inline: var(--sp-3);
    cursor: pointer;
  }

  /* ---- foot: reset only (no apply: saves commit on every gesture) ---- */
  .edit-foot {
    display: flex;
    gap: 10px;
    margin-top: auto;
    padding-bottom: var(--sp-1);
  }

  .reset-btn {
    flex: 1;
    min-height: 52px;
  }

  /* ---- T12 A manual correction + B dewarp: the correct button
     fills the empty space above «Restablecer»; the dewarp row shows
     the toggle with the advisory curved-page chip. ---- */
  .edit-foot {
    flex-direction: column;
  }

  .correct-btn {
    flex: none;
    width: 100%;
    min-height: var(--touch-min);
  }

  .dewarp-row {
    display: flex;
    align-items: center;
    gap: 10px;
  }

  .dewarp-row .rot-btn {
    flex: 1 1 auto;
  }

  .dewarp-row .rot-btn[aria-pressed="true"] {
    background: var(--accent-soft);
    border-color: var(--accent);
  }

  .curved-chip {
    display: inline-flex;
    align-items: center;
    gap: var(--sp-1);
    margin: 0;
    flex: none;
    font-size: var(--fs-xs);
    color: #f0e7d2;
    background: rgba(7, 8, 12, 0.72);
    padding: 6px 10px;
    border-radius: var(--rfull);
    border: 1px solid rgba(216, 173, 106, 0.5);
  }
</style>
