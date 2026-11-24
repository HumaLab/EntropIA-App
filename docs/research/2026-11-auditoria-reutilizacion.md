# Auditoría de reutilización: 15 proyectos de captura para EntropIA App

Fecha: 2026-11-24. Alcance: auditoría técnica y funcional, de solo lectura. No se modificó el código de producción.

## Resumen

- **Lo más valioso para reutilizar** es el procesamiento de imagen de **MakeACopy** (Apache-2.0, Java puro, sin OpenCV): homografía, realce y binarización para la versión editada de una página. Sirve tal cual dentro de `tauri-plugin-capture`.
- **En audio, EntropIA ya está por delante** de los proyectos auditados. Ninguno graba en un formato que sobreviva a un cierre (ADTS) ni recupera por tramas como `AdtsRecovery.kt`. De ellos conviene tomar piezas chicas: el control de espacio en disco, el manejo de llamadas y del foco de audio, y la selección de micrófono USB o Bluetooth.
- **Para la fase 5 (iOS)**, el backend Swift de `tauri-plugin-audio-recorder` (MIT) es un buen esqueleto. El de `tauri-plugin-camera` no se puede copiar: no tiene archivo de licencia.
- **Para la interoperabilidad**, `tropy-capture` (MIT) documenta el JSON-LD de importación de Tropy. Es una opción de exportación muy valiosa para historiadores, y encaja con la ficha Dublin Core que ya tiene EntropIA.
- **sherpa-onnx** (Apache-2.0, muy activo) es el camino para transcripción, detección de voz y separación de hablantes en el teléfono. Hoy el plan deja eso fuera de alcance: queda como etapa futura.
- **Hay que evitar** las dependencias propietarias de Google Play (ML Kit), los servicios en la nube (Supabase, Mistral, Google Vision, RERUM, Google Maps), LAME (LGPL) y los repos sin licencia.
- **Un hallazgo en el propio repo:** `plugins/tauri-plugin-capture/android/build.gradle.kts` sigue declarando `play-services-mlkit-document-scanner:16.0.0-beta1`, una dependencia de la comparación de cámaras de la fase 0. Es propietaria, depende de Google Play services y contradice la decisión de usar CameraX. Conviene sacarla antes de distribuir (fase 4).

## Método

- Los 15 repos se clonaron en `/tmp/entropia-audit/repos/`, fuera del repo de la app, con historia completa (`--filter=blob:none`). No se compiló ni se ejecutó nada de ellos.
- Los datos de mantenimiento salen de `git log`: primer y último commit, commits totales y de los últimos 12 meses, autores, etiquetas, archivos de test. Los problemas reportados, las estrellas y el estado salen de la API de GitHub.
- La lectura del código se repartió entre exploradores de solo lectura, uno por grupo de repos, con referencias `archivo:línea`. Las afirmaciones de más consecuencias (licencias, rutas clave, formato de audio de ODK y dependencia de LAME) se volvieron a comprobar a mano.
- **Límites:**
  - Los tamaños de modelos y binarios por ABI son estimaciones de la documentación, no medidas.
  - Las licencias de los modelos se tomaron de los README y de las fichas de modelo de cada repo. Antes de incluir un modelo hay que revisar su ficha en la fuente original y fijar su revisión.
  - Los números de línea se refieren a los commits clonados el 2026-11-24.

## Línea de base: EntropIA hoy

| Capa | Qué hay | Referencia |
|---|---|---|
| Interfaz | Svelte 5 + TS; fachada tipada de comandos del plugin | `apps/mobile/src/lib/capture.ts` |
| Núcleo Rust | rusqlite (lotes, ítems, páginas, archivos, consentimiento, marcadores, exportaciones), revisiones, acuse de recibo, paquete BagIt Zip64 en modo *store* con sha256 en streaming | `apps/mobile/src-tauri/src/store/*.rs`, `src/export/mod.rs` |
| Plugin nativo | `tauri-plugin-capture`: 27 comandos; escritorio no soportado | `plugins/tauri-plugin-capture/src/lib.rs` |
| Cámara | Actividad CameraX propia, 4:3, `CAPTURE_MODE_MAXIMIZE_QUALITY`, JPEG q90, tope de 100 MP, sin ubicación, chequeo de formato por bytes | `CameraXCaptureActivity.kt`, `CameraCapture.kt` |
| Edición | `Matrix.setPolyToPoly` (cuatro esquinas a mano), rotación de 90°, enderezado de ±15°, orientación horneada en los píxeles, la edición se guarda como archivo nuevo, `stripLocation()` | `ImageEdit.kt` |
| Grabación | `MediaRecorder` AAC-LC ADTS 48 kHz mono 128 kbps; servicio en primer plano de tipo `microphone`; `PARTIAL_WAKE_LOCK`; checkpoint cada 10 s; pausa y reanudación; nivel por `maxAmplitude()` | `RecordingService.kt`, `SessionStore.kt` |
| Recuperación | Recorre las tramas ADTS, corta en la última completa (se pierde como mucho una trama, unos 21 ms) y retoma agregando un segmento | `AdtsRecovery.kt` |
| Exportación | Hoja de compartir con `FileProvider` y SAF `CREATE_DOCUMENT` | `CapturePlugin.kt` |
| Tests | Rust (≈1000 líneas en `store/tests.rs`, `tests/export_v1.rs` contra `spec/tools/validate-package.py`); 14 suites de vitest; **ningún test de Kotlin** | — |
| Medidas de la fase 0 | 2 h con la pantalla apagada: 117,7 MB y 9 % de batería; corte recuperado con 0 bytes perdidos; Zip64 de 4,8 GB con 29 MB de heap | `docs/fase-0-resultados.md` |

Faltan hoy: detección automática de bordes, realce para la versión editada, tests de Kotlin, manejo de llamadas y del foco de audio, control de espacio durante la grabación, iOS y exportación a otros formatos (Tropy).

## Matriz comparativa

Actividad: commits en los últimos 12 meses, autores y fecha del último commit. Tests: archivos de test en el repo.

| Repo | Stack | Licencia | Actividad | Tests | Componentes útiles | Veredicto | Riesgo |
|---|---|---|---|---|---|---|---|
| egdels/makeacopy | Android Java, CameraX, ONNX Runtime reducido | Apache-2.0 | 682 · 3 · 2026-11-20 | 491 | Homografía, realce, Sauvola, detector de esquinas DocQuad, PDF con capa de texto propia, OCR Paddle | **Reutilizar** (raster) / **adaptar** (esquinas, PDF) | Medio: compilar ONNX Runtime reducido; peso de modelos |
| lucianRME/rme-pdf-scanner | Kotlin, Compose, Room | Apache-2.0 (marca restringida) | 149 · 1 · 2026-11-03 | 197 | PDF con capa de texto (PdfBox), filtros, copia segura para compartir, redacción, tamaño objetivo | **Adaptar ideas** | Alto: depende de ML Kit y Play services |
| codegeasse1/DocuScan | Kotlin, Compose, OpenCV 4.13 | MIT (porta código Apache de MakeACopy) | 76 · 1 · 2026-09-24 | 0 | Detección de esquinas con consenso y Hough, relación de aspecto proyectiva | **Adaptar** (algoritmo) | Medio: sin tests; un solo autor; código asistido por IA |
| REBEL-ROOT/DocScannerPro | Kotlin, OpenCV 4.14, Tesseract4Android | MIT | 14 · 2 · un solo fin de semana | 4 | OCR Tesseract sin conexión, importación de JPEG sin recodificar, herramientas PDF | **Adaptar** (patrón de OCR) | Alto: madurez baja; PIN con hash sin sal |
| SuiYueMengHen/ClearScan | Kotlin, OpenCV 4.12, llama.cpp incluido | MIT (dependencias problemáticas) | 6 · 1 · un solo día | 17 propios | Detector de bordes en varios planos, división de libro abierto | **Adaptar** (detector) / **rechazar** el resto | Alto: ML Kit, modelo Hunyuan con licencia propia, Activity de 4300 líneas |
| Haroon966/TileOCR | Kotlin, OpenCV, TFLite | MIT (código) | 10 · 2 · 2026-10-08 | 14 | Unión de tomas por homografía, `QuadMath`, PDF con capa de texto | **Adaptar** solo `QuadMath`; **rechazar** OCR y captura | Alto: OCR solo en la nube; `u2netp.tflite` sin procedencia |
| vdo/FRecorder | Android Java/Kotlin, MVP | Apache-2.0 + **TAndroidLame (LGPL)** | 24 · 17 · 2026-02-10 | 1 | Control de espacio, dispositivos USB, efectos para WAV | **Adaptar piezas chicas** | Medio: fork detenido con issues cerrados; LAME |
| brenogonzaga/tauri-plugin-audio-recorder | Rust (cpal, hound), Kotlin, Swift | MIT | 13 · 3 · 2026-08-23 | 3 | Backend iOS con `AVAudioSession` y manejo de interrupciones | **Adaptar** (iOS); **no** usar tal cual | Alto si se usa tal cual: sin servicio en primer plano, `.m4a` en caché |
| kessdev/tauri-plugin-camera | Rust, Kotlin CameraX 1.5.1, Swift AVFoundation | **Sin archivo de licencia** (solo un campo MIT en manifiestos) | 70 · 2 · 2026-10-15 | 3 | Esqueleto iOS, forma de `CameraCapabilities` | **Solo ideas** hasta que tenga licencia | Alto: legalmente, todos los derechos reservados |
| graytape/tropy-capture | JS sin dependencias, IndexedDB | MIT | 9 · 1 · 2026-11-16 | 0 | JSON-LD de Tropy, plantillas `.ttp`, estructura del paquete | **Adaptar** (formato, en Rust) | Bajo: solo se toma el formato |
| getodk/collect | Android multimódulo | Apache-2.0 | 1691 · 200 · 2026-11-20 | 739 | Interfaz `Recorder` con dobles de prueba, Robolectric, borradores, cifrado de envíos, `ImageCompressor` | **Adaptar patrones** | Bajo; evitar el módulo `google-maps` |
| epicollect5/epicollect5-mobile-app | Vue 3, Ionic, Capacitor 8 | MIT | 884 · 3 · 2026-11-17 | 157 | Esquema de formulario en JSON con saltos, cambio de tamaño con `stripGps`, medios en dos fases | **Adaptar patrones**; **evitar** el audio | Medio: audio atado al WebView, servicio `specialUse`, `allowBackup=true` |
| gbrlpzz/collect | React 19 PWA, IndexedDB, Supabase | Apache-2.0 | 372 · 2 · 2026-09-21 | 32 | Cola con acuse de recibo, exportación con DataCite, CSV y GeoJSON, hashes de medios | **Adaptar** (exportación y cola) | Medio: supone servidor y cuentas |
| oss-slu/lrda_mobile | Expo React Native | MIT | 117 · 30 · 2026-11-22 | 11 | Notas de campo con texto enriquecido, interruptor de ubicación, etiquetas | **Solo ideas** | Alto: cuentas, proxy S3 por HTTP sin cifrar, clave de Google Maps |
| k2-fsa/sherpa-onnx | C++, ONNX Runtime; Kotlin, Swift y Rust oficiales | Apache-2.0 | 790 · 299 · 2026-11-23 | 126 | Detección de voz, ASR sin conexión (Whisper), separación de hablantes, identificación de idioma, puntuación | **Adaptar, más adelante** | Medio: memoria y temperatura en 2 h; licencias de los modelos |

## Detalle por repositorio

### Captura de documentos

#### egdels/makeacopy: el núcleo reutilizable

- **Raster, Java puro, sin dependencias** (`app/src/main/java/de/schliweb/makeacopy/utils/image/`):
  - `raster/Homography.java` con `of()` y `warpReplicate()`: homografía con interpolación bilineal. Es una alternativa a `Matrix.setPolyToPoly` que no depende de `Bitmap`, así que se puede usar por bloques en imágenes grandes;
  - `raster/Enhance.java` con `apply(int[], w, h)`: blanco del papel por bloques, estiramiento de la tinta y máscara de enfoque;
  - `raster/BlackWhite.java` con `apply()`: binarización de Sauvola después de `flatten()`. Es la técnica adecuada para papel antiguo con manchas;
  - `DocumentCleanupProcessor.java` con `apply()`: el modo `ORIGINAL` deja pasar la imagen sin tocar. Coincide con la regla de EntropIA de que el original nunca cambia.
- **Esquinas** (`ml/corners/`):
  - `DocQuadDetector.java`, `RotatingDocQuadDetector.java` (gira la imagen y combina resultados para documentos inclinados), `DocQuadPostprocessor.postprocess()`, `EdgeSnapCornerRefiner.java`, `ThrottledDocQuadLiveDetector.java` y `OneEuroCornerSmoother.java` para el visor en vivo;
  - corre el modelo propio `DocQuadNet-256` (ONNX, Apache-2.0 según `training/README.md`) con una compilación reducida de ONNX Runtime (`scripts/build_onnxruntime_android.sh`).
- **PDF:** `utils/export/PdfCreator.java` con `createSearchablePdf()`, `PdfWriter.java` y `GlyphlessFont.java`. Escribe el PDF él mismo, sin PdfBox ni iText; PdfBox solo aparece en los tests (`app/build.gradle:226-227`).
- **OCR:** `utils/ocr/paddle/PaddleOcrEngine.java` (implementa `OcrEngine`) con los modelos PP-OCRv5 mobile en formato `.ort` (Apache-2.0). El detector pesa unos 4,7 MB y cada reconocedor, entre 7 y 16 MB.
- **Ubicación:** no se encontró código que quite la ubicación de las fotos. EntropIA ya lo resuelve en `ImageEdit.stripLocation()`.
- **Issues:** `#104`, un error de rotación al volver a editar (cerrado en 4.9.x). Muestra que el estado de la rotación es un punto frágil, también en EntropIA.

**Veredicto:** copiar `Homography`, `Enhance`, `BlackWhite` y `Gray` al plugin, con el aviso de licencia Apache (ver «Licencias»). Adaptar `DocQuadDetector` como **sugerencia** de esquinas que el usuario confirma: nunca recorta solo. El OCR queda para una etapa futura.

#### lucianRME/rme-pdf-scanner

- La captura depende de ML Kit: `MainActivity.kt:1986` y `:2763` con `GmsDocumentScannerOptions`. El OCR, de `ocr/MlKitOcrEngine.kt`. Es propietario y depende de Google Play: **no reutilizar**.
- Patrones que valen como referencia:
  - `sharesafe/ShareSafeCopyEngine.kt:20` con `prepareDocument()`: copia saneada, marca de agua, tamaño objetivo y verificación;
  - `redaction/SecureRedactedPdfEngine.kt` y `RedactedPdfVerifier.kt`: redacción irreversible, verificada;
  - `targetsize/TargetSizePdfEngine.kt`: búsqueda de calidad para entrar en un límite de tamaño;
  - `backup/crypto/EncryptedBackupEnvelope.kt`.
  
  Encajan con «paquete con contraseña» y con compartir de forma segura fragmentos de entrevistas o documentos sensibles.
- Tiene topes de 20 páginas y 12,5 MP (`DocumentAcquisitionCoordinator.kt`), incompatibles con el contrato de EntropIA.

#### codegeasse1/DocuScan

- `scan/Cleanup.kt` con `detectCorners()`: Canny, umbral adaptativo y Otsu; `findContours` y `approxPolyDP` con cinco epsilons; puntaje por consenso (`quadEdgeSupport`, `parallelismScore`), Hough como respaldo (`detectQuadFromHoughLines()`) y `refineCornerNear()` para afinar una esquina con un toque.
- `scan/WarpTarget.kt` con `estimateProjectiveAspectRatio()` (Zhang y He): calcula la proporción real de la hoja a partir de la perspectiva. Es una mejora directa para el `rectToQuad` de EntropIA, que hoy no estima la proporción.
- `Cleanup.apply()` es un **port de MakeACopy** (Apache-2.0, con crédito) dentro de un repo MIT: conviene tomar ese código de MakeACopy, no de acá.
- No tiene tests. El historial muestra PR generados con «ChatGPT Codex Connector» (`#17`) y fallos de compilación en CI (`#13`, `#14`).

**Veredicto:** adaptar el algoritmo de esquinas y la estimación de proporción, reescritos y con tests propios. Suma OpenCV (Apache-2.0, unos 10 a 30 MB por ABI): compararlo con DocQuad de MakeACopy antes de elegir.

#### REBEL-ROOT/DocScannerPro

- `core/ocr/OcrEngine.kt` con `recognizeText()`: Tesseract (`TessBaseAPI`, `OEM_LSTM_ONLY`) en una única instancia protegida por `Mutex`; modelos `eng` y `hin` (Apache-2.0). Es el único repo con OCR sin conexión ya andando.
- `core/cv/FileStorageManager.kt` con `importJpegFile()`: importa sin recodificar, que es lo correcto.
- `security/VaultManager.kt`: PIN con SHA-256 sin sal. **No usar.**
- Todo el historial ocurre entre el 5 y el 6 de septiembre de 2026, con documentación con aspecto de plantilla: madurez baja.

#### SuiYueMengHen/ClearScan

- De sus 2879 archivos, la mayoría es `third_party/llama.cpp/` incluido en el repo; el código propio son unos 15 archivos.
- `DocumentEdgeDetector.kt` con `detect()` y `scoreQuad()`: combina gris, gris ecualizado y canales RGB, con Canny, Scharr y Otsu, y afina las esquinas con `cornerSubPix`. `BookPageSplitter.split()` separa las dos páginas de un libro abierto por el lomo. Las dos ideas son útiles para archivos.
- Riesgos:
  - `BarcodeAnalyzer.kt` usa ML Kit `barcode-scanning:17.3.0`, propietario;
  - el modelo de traducción `Hy-MT2-1.8B-Q4_K_M.gguf`, de 1,1 GB, se descarga y tiene licencia propia de Tencent;
  - una sola Activity de unas 4300 líneas;
  - solo compila para arm64;
  - historial de un solo día.

**Veredicto:** adaptar las ideas del detector en varios planos y de la división de libro. Rechazar el resto.

#### Haroon966/TileOCR

- `stitch/OpenCvDocumentStitcher.kt` con `stitch()`: une varias tomas de una hoja grande (planos, diarios) encadenando homografías con SIFT u ORB y RANSAC.
- `doc/QuadMath.kt`: geometría de cuadriláteros sin dependencias, con tests (`QuadMathTest`).
- Para EntropIA no sirve:
  - el OCR es **solo en la nube**: `MistralOcrClient.kt` y `GoogleVisionOcrClient.kt`. El documento del producto promete PaddleOCR sin conexión, pero no está implementado;
  - captura con ML Kit (`MlKitDocumentScan.kt`);
  - `assets/u2netp.tflite` no indica de dónde salió ni con qué licencia.

**Veredicto:** de acá solo `QuadMath` y la idea de unir tomas, por si aparece la necesidad de documentos de gran formato.

### Grabación de audio

#### vdo/FRecorder

- Es un fork de `Dimowner/AudioRecorder` con los issues desactivados. Conviene seguir el proyecto original.
- **Lo útil:**
  - `RecordingService.java` con `hasAvailableSpace()`: detiene la grabación y avisa cuando falta espacio;
  - `audio/AudioDeviceManager.java`: enumera micrófonos USB y con cable, y los usa con `setPreferredDevice`. En el original hay trabajo para micrófonos Bluetooth (`#183`).
- **Lo que no:**
  - `com.github.naman14:TAndroidLame:1.1` (`app/build.gradle:113`), el codificador MP3 LAME, con licencia LGPL;
  - el WAV, que solo cierra su cabecera al detenerse: un cierre deja el archivo sin cabecera;
  - no usa `WakeLock`;
  - no maneja llamadas mientras graba: `ARApplication.kt` solo pausa la reproducción.
- Los efectos (filtro pasa altos, compuerta de ruido, `NoiseReducer`) son propios, pero solo funcionan sobre WAV.

#### brenogonzaga/tauri-plugin-audio-recorder

- Comandos: `start_recording`, `stop_recording`, `pause_recording`, `resume_recording`, `get_status`, `get_devices`, `get_channels`, `check_permission` y `request_permission` (`src/commands.rs`). Usa Tauri 2.9.5, compatible.
- **Android:** `AudioRecorderPlugin.kt` usa `MediaRecorder` con MPEG_4/AAC, escribe `.m4a` en `cacheDir` y pide el foco de audio con `AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE`. **No tiene servicio en primer plano** (la búsqueda de `startForeground` no da resultados; el issue `#1`, sobre grabar en segundo plano, se cerró sin soporte). No mide el nivel. Un cierre deja un `.m4a` ilegible.
- **iOS:** `AudioRecorderPlugin.swift` usa `AVAudioRecorder` con `playAndRecord` y `allowBluetooth`. Escucha `AVAudioSession.interruptionNotification`: pausa ante una llamada o Siri y retoma con `.shouldResume`.

**Veredicto:** no usarlo junto a `tauri-plugin-capture`, porque los dos competirían por el micrófono. Adaptar el backend Swift como esqueleto de la fase 5.

#### getodk/collect, módulo `audio-recorder`

- `recording/internal/ForegroundServiceAudioRecorder.kt`, `recording/AudioRecorderService.kt` y `mediarecorder/MediaRecorderRecordingResource.kt:49-62`. Graba en **MPEG-4 a 32 kHz**, o AMR_NB a 8 kHz. No sobrevive a un cierre: el grabador de EntropIA es mejor.
- **Lo valioso es cómo lo prueba:** detrás de una interfaz `Recorder` (`recorder/Recorder.kt:21`) hay dobles de prueba (`FakeRecorder`, `StubAudioRecorder`) y tests de Robolectric del servicio (`AudioRecorderServiceTest`). Es el molde para cubrir el hueco de tests de Kotlin de EntropIA.

### Formularios, datos y exportación

#### getodk/collect, el resto

- **Formularios:** JavaRosa y XForms (`forms/`, `entities/`). **Evitar:** es un motor completo, demasiado para una ficha Dublin Core.
- **Borradores y recuperación:** `savepoints`, `ProcessRestoreDetector.kt` y `tasks/SaveFormToDisk.java`. El patrón de autoguardado en un punto de recuperación se puede pasar a rusqlite.
- **Cifrado:** `utilities/EncryptionUtils.java:76`, con `encryptSubmissionFiles` en `:429`. Envuelve con RSA una clave AES aleatoria, pero usa MD5 (`:136`, `:199`). Para «paquete con contraseña», tomar el diseño de sobre con Argon2id y AES-GCM, escrito en Rust, y no copiar MD5.
- **Fotos:** `androidshared/.../bitmap/ImageCompressor.kt`, con su test `keepExifAfterScaling` (`ImageCompressorTest.kt:122`). Sirve para las miniaturas y vistas previas.

#### epicollect5-mobile-app

- **Ficha:** esquema de proyecto en JSON (`src/models/form-model.js`, `project-model.js`) con saltos (`src/use/questions/handle-next.js:38-39`). Es un buen molde para una ficha versionada en JSON, validada en Rust y mostrada en Svelte, si alguna vez hace falta más de un tipo de ficha.
- **Fotos:** `src/services/filesystem/resize-photo-service.js` llama a `exifService.copyExifSegment(..., {stripGps})`. Es el mismo contrato que EntropIA, ya implementado.
- **Medios en dos fases:** se guardan primero en una carpeta temporal (`cached`) y se mueven al confirmar (`stored`), con `clearTemporaryDir` para limpiar lo que quedó.
- **Evitar:**
  - el audio de `ModalAudioRecord.vue`, con `cordova-plugin-media` y sin servicio en primer plano;
  - en `AndroidManifest.xml:58-87`, el servicio `specialUse` para que el sistema no cierre la app, `allowBackup="true"` y `requestLegacyExternalStorage`;
  - la telemetría de Rollbar.

#### gbrlpzz/collect

- **Exportación:** `src/lib/checkpointExport.ts` con `buildClientCheckpointArchive()`. Arma un manifiesto, el esquema versionado, los datos en JSONL, CSV y GeoJSON, `datacite.json`, un diccionario de datos y un README, y protege las celdas CSV contra inyección de fórmulas (`csvCell`). Es un buen molde para un **anexo opcional de lectura humana** dentro del paquete BagIt: los historiadores abren CSV, no JSON.
- **Cola local:** `src/lib/localStore.ts` (`commitLocalSubmission`, `acquireSyncLease`, `recordOutboxFailure`) y `mediaIntegrity.ts` con `sha256Blob()`. La cola con acuse de recibo y lease encaja con un futuro envío a EntropIA-Cloud.
- La sincronización con Supabase, tus y la telemetría de Vercel se descartan.

#### oss-slu/lrda_mobile

- Notas etnográficas con texto enriquecido: `lib/components/NoteEditor.tsx` y `lib/hooks/useNoteEditor.ts`, con TipTap sobre `@10play/tentap-editor`.
- Interruptor de ubicación en `useNoteLocation.ts`, que guarda `(0,0)` para decir «sin ubicación». **No copiar esa convención:** guardar `null` y una marca explícita.
- Etiquetas en `tagging.tsx`.
- Todo está atado a cuentas (`better-auth`), a una API propia y a un proxy S3 por HTTP sin cifrar (`S3_proxy.ts:7`). El código de React Native no sirve en Tauri: **solo ideas** (notas de campo enriquecidas ligadas a un ítem o a un marcador de la entrevista).

#### graytape/tropy-capture

- `dist/tropy.js`:
  - `URIS` en `:5`: Dublin Core y `tropy#collection`, `box` y `folder`;
  - `TROPY_CONTEXT` en `:93`;
  - `buildTropyJson()`: un `@graph` de `Item` con `photo[]`, y en cada foto `path`, `checksum`, `mimetype`, `width` y `height`;
  - `encodeMetadataValue()`: tipos XSD y fechas de Tropy;
  - `BUILTIN_TEMPLATES` (genérica y correspondencia) y `normalizeTemplate()`, que lee plantillas `.ttp`;
  - `exportFileMap()`, `validateSession()` y `buildManifest()`.
- Sin dependencias, MIT. La ficha de EntropIA (título, creador, fecha, procedencia con archivo, fondo, caja, legajo y folio, derechos) se traduce casi uno a uno a la plantilla de Tropy.

**Veredicto:** reimplementar en Rust un exportador «Paquete para Tropy» que reuse las URIs y la estructura. Es un formato aparte del contrato v1 con Lite/Pro, que no cambia.

### Cámara en Tauri

#### kessdev/tauri-plugin-camera

- Comandos en `src/lib.rs`: `start_preview`, `capture`, `set_zoom`, `set_focus_point`, `set_exposure_*`, `get_capabilities`, etc.
- **Android:** `CameraPlugin.kt`, con CameraX 1.5.1 y una vista previa nativa sobre el WebView.
- **iOS:** `ios/Sources/CameraPlugin.swift` y `CameraView.swift`, con AVFoundation y `AVCapturePhotoOutput`.
- En el teléfono devuelve **rutas, no bytes**: compatible con la regla de 100 MP. Pero fija la orientación en 1, no quita la ubicación y en iOS acepta HEIF.
- **Licencia:** no hay archivo `LICENSE`; solo `license = "MIT"` en `Cargo.toml:6` y en `package.json`, y la API de GitHub da `license: null`. Sin el texto de la licencia, el código no se puede copiar. Además declara que se desarrolló con herramientas de IA.

**Veredicto:** solo ideas para la fase 5, como la estructura de `CameraCapabilities` y el manejo de la capa de vista previa. Si se quiere usar, pedirle al autor que agregue el archivo de licencia.

### Transcripción y análisis en el teléfono

#### k2-fsa/sherpa-onnx

- **Interfaz:** API en C (`sherpa-onnx/c-api/c-api.h`) con bindings oficiales:
  - Kotlin: `android/SherpaOnnxAar/.../OfflineRecognizer.kt`, `Vad.kt`, `OfflineSpeakerDiarization.kt`, `SpokenLanguageIdentification.kt`, `OfflinePunctuation.kt`;
  - Swift, por xcframework;
  - **un crate de Rust oficial**: `sherpa-onnx/rust/sherpa-onnx/Cargo.toml`, Apache-2.0, v2.0.3, con ejemplos de Tauri en `tauri-examples/`.
- **Encaje con Tauri:** el crate de Rust se puede usar desde `src-tauri` y da un solo camino para Android e iOS. Ojo: `sherpa-onnx-sys/build.rs` descarga binarios de GitHub si no se fija `SHERPA_ONNX_LIB_DIR`. Hay que fijarlo, para que la compilación sea reproducible y sin red.
- **Licencias:** el núcleo usa ONNX Runtime (MIT) y kaldi-native-fbank, todo permisivo. espeak-ng (GPL) ya no se usa desde la v2.0, y `-DSHERPA_ONNX_ENABLE_TTS=OFF` deja afuera toda la síntesis de voz.
- **Formato de entrada:** solo lee WAV, y los modelos esperan 16 kHz mono. El AAC de 48 kHz hay que decodificarlo y remuestrearlo antes, con `MediaCodec` o con Symphonia (MPL-2.0, ver «Licencias»), por tramos: 2 h a 16 kHz en float ocupan unos 230 MB.
- **Modelos para español:**
  - Whisper multilingüe (MIT) es la opción;
  - Parakeet es solo inglés (CC-BY-4.0); Canary es multilingüe, pero hay que verificar la licencia de cada versión;
  - SenseVoice, Moonshine, Zipformer y Paraformer no tienen modelo en español;
  - la detección de palabras clave no existe en español (issue `#3631`).
- **Separación de hablantes:** segmentación con `pyannote/segmentation-3.0` (MIT, de descarga restringida en Hugging Face: hay que guardar el ONNX en el repo) y huellas de voz con 3D-Speaker (Apache-2.0) o WeSpeaker (verificar). **Detección de voz:** Silero (MIT según sherpa: verificar en la fuente original).

**Veredicto:** es el camino recomendado si se decide procesar en el teléfono, pero el `PLAN.md` lo deja fuera de alcance. La primera pieza útil sería la detección de voz, que pesa menos de 1 MB: con ella se pueden sugerir marcadores o detectar silencios largos durante la grabación, sin transcribir.

## Licencias

### Código

| Licencia | Proyectos | Qué implica para EntropIA (MIT) |
|---|---|---|
| MIT | DocuScan, DocScannerPro, ClearScan, TileOCR, tauri-plugin-audio-recorder, tropy-capture, epicollect5, lrda_mobile | Se puede copiar conservando el aviso de copyright. |
| Apache-2.0 | makeacopy, rme-pdf-scanner, FRecorder, ODK Collect, gbrlpzz/collect, sherpa-onnx | Compatible con MIT. Hay que conservar la licencia y los archivos `NOTICE`, y marcar los archivos modificados. Se recomienda agregar `THIRD_PARTY_NOTICES.md` y mantener la cabecera Apache en los archivos copiados. rme-pdf-scanner restringe además el uso de su marca (`TRADEMARKS.md`). |
| Sin archivo de licencia | kessdev/tauri-plugin-camera | No se puede copiar. |
| Copia derivada | DocuScan (`Cleanup.kt`, port de MakeACopy) | Tomar ese código de MakeACopy, con la cadena de licencia limpia. |

### Dependencias

| Dependencia | Licencia | Dónde aparece | Decisión |
|---|---|---|---|
| ML Kit / Google Play services | Términos propietarios de Google | rme-pdf-scanner, ClearScan, TileOCR, **y EntropIA** (`play-services-mlkit-document-scanner:16.0.0-beta1`) | Sacarla de EntropIA antes de la fase 4; no sumar otra. |
| TAndroidLame (LAME) | LGPL | FRecorder | No incorporar. |
| OpenCV Android 4.9 a 4.14 | Apache-2.0 | DocuScan, DocScannerPro, ClearScan, TileOCR | Aceptable; tiene costo de tamaño. |
| Tesseract4Android, tessdata | Apache-2.0 | DocScannerPro | Aceptable para un OCR futuro. |
| ONNX Runtime | MIT | makeacopy, sherpa-onnx | Aceptable. |
| PdfBox-android | Apache-2.0 | rme-pdf-scanner, DocScannerPro; tests de makeacopy | Aceptable; preferir el escritor propio de MakeACopy. |
| BouncyCastle | MIT | rme-pdf-scanner | Aceptable. |
| Symphonia | MPL-2.0 | Ejemplos de Tauri de sherpa; ya está en el escritorio de EntropIA | Copyleft débil, por archivo: aceptable si no se modifican sus archivos. |
| llama.cpp | MIT | ClearScan | Irrelevante. |
| Supabase, Vercel Analytics, Rollbar, better-auth, Google Maps, Mistral, Google Vision | Servicios externos | gbrlpzz/collect, epicollect5, lrda_mobile, TileOCR | Contradicen «sin red ni cuentas»: excluir. |

### Modelos de IA

| Modelo | Licencia declarada | Estado |
|---|---|---|
| DocQuadNet-256 (makeacopy) | Apache-2.0, entrenado por el autor | Verificar la procedencia de los datos de entrenamiento (`training/README.md`). |
| PP-OCRv5 mobile (makeacopy) | Apache-2.0 | Bien documentado (`third_party_licenses/paddleocr/`). |
| tessdata `eng`/`hin` (DocScannerPro) | Apache-2.0 | Para español falta `spa.traineddata` (Apache-2.0). |
| `u2netp.tflite` (TileOCR) | No declarada | No usar. |
| Hy-MT2-1.8B (ClearScan) | Licencia propia de Tencent | No usar. |
| Whisper (por sherpa-onnx) | MIT | Apto. |
| NeMo Parakeet / Canary | CC-BY-4.0, según la versión | Exige atribución; verificar cada versión. |
| pyannote segmentation-3.0 | MIT, descarga restringida | Apto; guardar el ONNX en el repo. |
| 3D-Speaker / WeSpeaker | Apache-2.0 / a verificar | Verificar WeSpeaker. |
| Silero VAD | MIT según sherpa | Verificar en la fuente y fijar la versión. |
| SenseVoice | Dudosa | Evitar; además no tiene español. |

## Integración con Tauri, Rust y lo nativo

| Componente | Dónde vive | Cómo se integra |
|---|---|---|
| Raster de MakeACopy (homografía, realce, Sauvola) | Kotlin/Java en `tauri-plugin-capture` | Copiar las clases Java (Gradle compila Java y Kotlin juntos). `ImageEdit.kt` las llama para generar la edición. El original no se toca y la interfaz sigue recibiendo solo rutas. |
| Sugerencia de esquinas (DocQuad u OpenCV) | Kotlin | Un comando nuevo, `suggest_corners(path) -> quad`, que corre sobre una copia reducida (unos 720 a 960 px). El usuario confirma en `PageEditor.svelte`. Si se elige DocQuad: ONNX Runtime reducido como `.so` por ABI. |
| Estimación de proporción (DocuScan) | Kotlin, o TS si se duplica la matemática | Reemplaza el cálculo del rectángulo de destino en `EditMath`. Es una función pura: test en JVM y espejo en `image-edit.test.ts`. |
| Control de espacio, llamadas y foco (FRecorder, plugin de audio) | `RecordingService.kt` | Chequeo de espacio libre en cada tick; `AudioManager.OnAudioFocusChangeListener` para pausar y poner un marcador ante una llamada. Si pausa sola o no, lo decide el producto. |
| Micrófono USB o Bluetooth | `RecordingService.kt` | `AudioDeviceInfo` con `setPreferredDevice`; probar en el dispositivo. |
| Tests de Kotlin (molde de ODK) | `android/src/test` | Interfaz `Recorder` con un doble de prueba; tests JVM de `AdtsRecovery.scanBytes` y de `EditMath`; Robolectric para el servicio. |
| Exportación a Tropy (tropy-capture) | Rust, junto a `export/mod.rs` | Un `tropy.jsonld` y una plantilla `.ttp` generados desde la ficha. Puede ir como anexo del paquete o como exportación aparte. No cambia `package-v1`. |
| Anexo de lectura humana (gbrlpzz/collect) | Rust | CSV protegido contra inyección y README; si va dentro del paquete, se registra en `files[]` o como tag file de BagIt. Requiere una decisión sobre el contrato. |
| iOS: grabación (plugin de audio) | Swift en un `ios/` nuevo del plugin | `AVAudioSession` en `playAndRecord`, con el modo de audio en segundo plano y manejo de interrupciones. **Riesgo:** `AVAudioRecorder` no escribe ADTS. Hay que codificar con `AVAudioEngine` y `AudioConverter`, o probar `ExtAudioFile` con `kAudioFileAAC_ADTSType` (a verificar en el dispositivo), para conservar la misma recuperación por tramas. |
| iOS: cámara | Swift | Hacerla propia con `AVCapturePhotoOutput` en JPEG, horneando la orientación, quitando la ubicación y con tope de píxeles; el plugin de kessdev sirve solo como guía. VisionKit, como ML Kit, no entrega el original: queda solo como asistente. |
| sherpa-onnx (futuro) | Rust en `src-tauri` | Crate `sherpa-onnx = "2.0.3"` con `SHERPA_ONNX_LIB_DIR` fijado; decodificación de AAC a PCM de 16 kHz por tramos; detección de voz primero. Tarea en segundo plano con progreso y cancelación. |

## Riesgos técnicos

| Riesgo | Probabilidad e impacto | Mitigación |
|---|---|---|
| Copiar código de un repo sin licencia (kessdev) | Media · alto (legal) | Prohibido hasta que haya un archivo `LICENSE`; dejarlo escrito en `THIRD_PARTY_NOTICES.md`. |
| Dependencia de ML Kit en producción | Ya presente · alto (sin conexión, F-Droid, Play) | Sacarla junto con el comando `capture_mlkit_scanner` de la fase 0, en un commit propio. |
| Memoria con imágenes de 100 MP en el realce | Alta · alto | Procesar por bloques o en una copia reducida para la vista previa; la edición final, por bloques con `Homography`. Probar en un teléfono de gama baja. |
| Regresiones de rotación al volver a editar (como `#104` de MakeACopy) | Media · medio | Tests JVM de la composición de rotación, enderezado y perspectiva. |
| Tamaño del APK por OpenCV u ONNX Runtime | Alta · medio | Elegir uno de los dos; compilar solo `arm64-v8a` y `armeabi-v7a`; medir el APK antes y después. |
| iOS no escribe ADTS de forma nativa con `AVAudioRecorder` | Alta · alto | Prueba técnica de iOS antes de la fase 5, como la fase 0 de Android. |
| Llamadas o Bluetooth cortan la grabación en silencio | Media · alto | Manejo del foco de audio y prueba en el dispositivo; un marcador automático de interrupción. |
| Licencias de modelos que cambian entre versiones | Media · medio | Fijar la revisión, guardar la ficha del modelo y su sha256 en el repo. |
| Memoria y temperatura al transcribir 2 h en el teléfono | Alta · medio | Fuera de v1; con detección de voz, modelos int8 y 1 o 2 hilos, en segundo plano. |
| Código con poca madurez o generado por IA (ClearScan, DocScannerPro, DocuScan, kessdev) | Alta · medio | No copiar a ciegas: tomar el algoritmo, reescribirlo con tests propios. |

## Recomendaciones de reutilización

**Reutilizar directamente**, con el aviso de licencia:

1. MakeACopy: `Homography.java`, `Enhance.java`, `BlackWhite.java` y `Gray.java`.

**Adaptar:**

2. Detección de esquinas como sugerencia. Primero comparar DocQuad de MakeACopy (ONNX) con el algoritmo de DocuScan y ClearScan (OpenCV), y elegir uno.
3. La estimación de proporción de DocuScan (`WarpTarget.estimateProjectiveAspectRatio`).
4. El control de espacio y los micrófonos USB de FRecorder; el manejo de interrupciones del plugin de audio para Tauri.
5. La estructura de tests de ODK (`Recorder` con dobles de prueba, Robolectric).
6. El formato JSON-LD y las plantillas de tropy-capture, como exportador en Rust.
7. La exportación de lectura humana de gbrlpzz/collect, como anexo opcional.
8. El esqueleto iOS de tauri-plugin-audio-recorder.
9. El diseño de sobre cifrado de ODK, reescrito con criptografía moderna para «paquete con contraseña».

**Implementar desde cero** (o ya resuelto):

10. Grabación y recuperación: EntropIA ya es mejor.
11. La cámara de Android: EntropIA ya es mejor.
12. El motor de formularios: no hace falta.
13. La cámara de iOS: ver «Integración».
14. Todo lo que hoy depende de la nube o de Google Play.

**Futuro, con una decisión de producto:**

15. sherpa-onnx (detección de voz, transcripción con Whisper, separación de hablantes).
16. OCR en el teléfono (PaddleOCR como en MakeACopy, o Tesseract con `spa`).

## Plan por etapas

Cada etapa lleva sus tests y su commit. Ninguna cambia `package-v1` sin pasar por el proceso de contrato de la fase 1.

**Etapa A: higiene, antes de la fase 4 (bajo riesgo, inmediata)**

1. Sacar ML Kit y el comando `capture_mlkit_scanner` de la fase 0 del plugin; regenerar los permisos. *Riesgo: ítem 5 (dependencias).*
2. Agregar `THIRD_PARTY_NOTICES.md` y la regla de no copiar código sin licencia.
3. Tests JVM de Kotlin: `AdtsRecovery.scanBytes` (con los casos de `scripts/adts-info.py`) y `EditMath`, con el molde de ODK.

**Etapa B: robustez de la grabación (fase 3)**

4. Control de espacio libre durante la grabación: detener y avisar con un margen, a unos 59 MB/h.
5. Foco de audio y llamadas: marcador de interrupción y pausa. El comportamiento exacto es una decisión de producto.
6. Selección de micrófono externo, USB o Bluetooth, con prueba en el dispositivo.

**Etapa C: documentos (fase 3, después de lo imprescindible)**

7. Copiar el raster de MakeACopy y ofrecer los filtros «original / realzado / blanco y negro» **solo en la versión editada**.
8. Estimar la proporción en la corrección de perspectiva.
9. Prueba técnica de sugerencia de esquinas, DocQuad contra OpenCV: precisión con documentos de archivo, latencia en gama baja y peso del APK. Integrar al ganador como sugerencia que el usuario confirma.

**Etapa D: interoperabilidad (después de la fase 2)**

10. Exportador «Paquete para Tropy»: `tropy.jsonld` y plantilla `.ttp` desde la ficha, en Rust, con tests contra los ejemplos de tropy-capture.
11. Evaluar un anexo CSV y README dentro del paquete; si cambia el contrato, va como `schema_version` 2.

**Etapa E: iOS (fase 5)**

12. Prueba técnica de iOS: AAC-LC en ADTS que sobreviva a un cierre, grabación en segundo plano de 2 h, interrupciones.
13. Backend Swift de grabación, a partir del esqueleto MIT del plugin de audio, con la misma recuperación por tramas.
14. Cámara Swift propia, con las mismas reglas que la de Android.

**Etapa F: análisis en el teléfono (fuera de v1; requiere una decisión de producto)**

15. Detección de voz de sherpa-onnx en Rust para sugerir marcadores y detectar silencios.
16. Transcripción local con Whisper int8 y separación de hablantes, respetando el consentimiento: nada sale del teléfono.
17. OCR en el teléfono, con PaddleOCR o Tesseract `spa`, si Lite/Pro deja de ser el único lugar de procesamiento.

## Anexo: ubicación de los clones

`/tmp/entropia-audit/repos/<dueño>__<repo>`; los metadatos de `git` están en `/tmp/entropia-audit/meta.txt`. Son temporales y se pueden borrar al cerrar la auditoría.
