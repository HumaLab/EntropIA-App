# Modelos neuronales livianos en EntropIA App (Android)

Fecha: 2026-11-26. Rama `feat/local-neural-models`. Seguimiento: `odd/tasks/modelos-neuronales-locales.md`. Reproducción de las medidas: `scripts/ml-bench/README.md`.

## Resumen

- **Motor: ONNX Runtime**, en CPU con 2 hilos y sin NNAPI. Un solo motor sirve para todos los modelos candidatos: documento, OCR, layout y audio. Paddle Lite está abandonado. LiteRT, NCNN y MNN obligan a convertir los modelos de Paddle y suman una segunda cadena de herramientas.
- **El tamaño es el costo principal.** El AAR oficial de ORT 1.32.0 suma **36,3 MB instalados** en arm64 (13,7 MB comprimidos). La compilación reducida, como la de MakeACopy, lo baja mucho, pero hoy no se puede hacer: `github.com/microsoft/onnxruntime` responde 404 (ver «Bloqueos»).
- **Los modelos no van dentro del APK.** Se descargan cuando el usuario los pide, con la revisión fijada y el sha256 verificado. Sin modelos, la app funciona igual que hoy.
- **Orientación de la página: el modelo neuronal gana con claridad.** PP-LCNet_x1_0_doc_ori acierta el 90,8 % con cobertura total. El clásico acierta el 76,1 %, pero solo se pronuncia en el 59,2 % de las páginas. Es la primera incorporación de la fase 1.
- **Esquinas: el clásico es mejor en nuestro conjunto.** Detecta el 66,7 % (IoU 0,982) contra el 33,3 % de DocQuadNet (IoU 0,974). Usar DocQuad solo cuando el clásico falla suma 1,6 puntos de detección. Esa ganancia no alcanza para justificar 13,4 MB: **DocQuad no se integra** hasta medirlo con fotos reales.
- **UVDoc (31,7 MB) solo en el modo Avanzado**, y nunca sobre todas las páginas: primero hay que detectar la curvatura (fase 4).
- **OCR: PP-OCRv6 tiny** (1,78 MB + 4,46 MB) es entre 4 y 7 veces más rápido que PP-OCRv5 mobile en escritorio. Falta medir su CER en español (fase 2).
- **Audio:** Silero VAD v5 (MIT, 2,3 MB) cuesta menos del 0,3 % de tiempo real. Whisper tiny int8 pesa unos **103 MB**, no "pocos MB", y su WER en español publicado es del 19,2 %.

## 1. Auditoría del código actual

### Pipeline de corrección automática (`AutoCorrect.correct`)

Corre fuera del hilo principal, en un ejecutor de un solo hilo, cancelable por `jobKey` (`CapturePlugin.kt:1472,1481,1626`). Recibe una decodificación de hasta 800 px y otra de unos 1600 px.

1. `PaperRegion.detect`: Otsu sobre la luminancia y tope de croma, cierre y apertura morfológicos, componente mayor (15 a 95 % del cuadro) que no toque los cuatro bordes, envolvente y candidatos de Hough. Cada candidato se puntúa por soporte de borde, relleno y contraste.
2. `EdgeRefine.refine`: estaciones cada 2 px en una banda del ±3 %. Busca el salto de luminancia más fuerte con veto de textura, descarta las estaciones junto a piel y reajusta cada lado con RANSAC y mínimos cuadrados totales. Solo gana si mejora el soporte y ninguna esquina se mueve más del 6 %.
3. Respaldo `CornerDetect.suggest`: Sobel, Otsu y Hough con combinaciones de dos líneas horizontales y dos verticales.
4. Compuerta `acceptQuad`: confianza ≥ 0,60, área entre 20 y 90 %, convexo, sin coincidir con el cuadro completo.
5. Proporción por Zhang y He, con ajuste a tamaños de papel estándar cuando se conoce la focal.
6. `PageOrientation`: Sauvola, barras de texto, voto por familias y puntaje de ascendentes. Se abstiene con motivo (`low-ink`, `few-bars`, `low-majority`…).
7. Enderezado de ±15° por proyección.
8. Recorte de bordes oscuros (tope del 8 %) con veto si hay tinta, y `SkinTrim` para dedos (tope del 6 %).

El original no se toca: el plugin devuelve parámetros y la edición se guarda como un archivo nuevo (`files.role = edited`). `Restablecer` borra la edición. La procedencia queda en `edit_state.edit_json`, local al teléfono y fuera del paquete (`spec/package-v1.md:116,123,166`).

### Qué resuelve bien cada pieza y dónde ayudaría un modelo

| Archivo | Resuelve bien | Límites | ¿Modelo? |
|---|---|---|---|
| `PaperRegion.kt` | Mesas con objetos y manos en el margen | Necesita una hoja clara y de poca saturación; falla con fondos claros parecidos al papel (0 % de detección con mesa clara en la evaluación) | Segmentación del papel: no hay ningún modelo con licencia permisiva que supere al clásico (ver §3) |
| `CornerDetect.kt` | Bordes nítidos, respaldo comprobable en la JVM | Las sombras suaves y las líneas de texto le ganan a los bordes de la hoja | DocQuad como respaldo: ganancia chica (§4) |
| `EdgeRefine.kt` | Pulgares sobre el borde, cuadriláteros flojos | Necesita 12 estaciones limpias por lado | No |
| `PageOrientation.kt` | No gira a ciegas; se abstiene | Se abstiene en el 41 % de las páginas y erra cuando se pronuncia (76 % de aciertos en la evaluación sintética) | **Sí: PP-LCNet** |
| `SkinTrim.kt` | Astillas de dedo después del recorte | Caja fija de croma; papel cálido | No por ahora |
| `ImageEdit.kt` | Edición horneada en un JPEG nuevo, filtros, ubicación | No corrige la curvatura | UVDoc selectivo (fase 4) |
| `CameraXCaptureActivity.kt` | Captura 4:3 sin pérdidas, sesión de ráfaga | Sin guía en vivo | No en la fase 1 (la detección en vivo cuesta batería) |
| `RecordingService.kt` | AAC-LC ADTS 48 kHz mono, recuperación por tramas, interrupciones | No analiza el contenido | VAD sobre una copia decodificada, solo para sugerir marcadores (fase 5) |

Conclusión de la auditoría anterior (`2026-11-auditoria-reutilizacion.md`) que ya no rige: ML Kit ya se quitó, ya hay 100 tests de Kotlin y la sugerencia de esquinas es Kotlin puro. Sigue vigente: sherpa-onnx es el camino para la transcripción, con la salvedad del choque de ORT (§2).

## 2. Motor de inferencia

| Motor | Licencia | Tamaño medido o publicado | Modelos de Paddle | Estado | Decisión |
|---|---|---|---|---|---|
| **ONNX Runtime 1.32.0 (AAR oficial)** | MIT | `.so` arm64 36 307 784 B (13 720 337 B con gzip -9); armeabi-v7a 25 791 836 B (12 444 293 B); AAR completo 59 335 382 B, sha256 `8e8dbb41…bfad628` | ONNX oficial en Hugging Face | Activo | **Elegido** |
| ORT, compilación reducida | MIT | Unos 4 a 6 MB por ABI según la documentación de ORT; MakeACopy la usa | Igual | Fuente no disponible hoy | Preferido cuando vuelva el repo |
| Paddle Lite | Apache-2.0 | — | Nativo | Sin mantenimiento (última etiqueta `v2.14-rc`) | Descartado |
| LiteRT | Apache-2.0 | Pequeño; GPU y NPU en la versión independiente | Hay que convertir (onnx2tf) | Activo | Descartado: conversión con riesgo y un segundo formato |
| NCNN, MNN | BSD-3 / Apache-2.0 | Pequeños | Hay que convertir | Activos | Descartados por la misma razón |

- **Aceleración:** solo CPU. NNAPI está obsoleto en Android 15, y MakeACopy midió que es unas 12 veces más lento (Pixel 7a: 620 ms contra 54 ms). XNNPACK no le dio ganancias. GPU y NPU quedan para cuando haya un dispositivo donde medirlos (T8).
- **sherpa-onnx** trae su propio `libonnxruntime.so`. Dos ORT en el mismo APK chocan (issue `k2-fsa/sherpa-onnx#3261`). Para la fase 5, Silero VAD corre directamente sobre nuestro ORT. Para la fase 6, hay que compilar sherpa-onnx enlazado a la misma versión de ORT, o usar solo su modelo exportado.

## 3. Inventario de modelos

Tamaños y sha256 **medidos sobre los archivos descargados** (`scripts/ml-bench/fetch_models.py`), no copiados de la tabla del pedido.

| Modelo | Función | Archivo y revisión | Bytes | sha256 | Licencia (código / pesos) | Pedido decía | Estado |
|---|---|---|---:|---|---|---:|---|
| DocQuadNet-256 | Esquinas y máscara | makeacopy `a72a7cf`, `docquadnet256_trained_opset17.ort` | 13 404 960 | `f0f2f52d…01e3e72a` | Apache-2.0 / Apache-2.0 (datos: UVDoc, SmartDoc CC-BY, CORD CC-BY, DTD) | 6,7 MB (FP16) | El FP16 no está publicado. No se integra (§4) |
| PP-LCNet_x1_0_doc_ori | Orientación 0/90/180/270 | HF `PaddlePaddle/PP-LCNet_x1_0_doc_ori_onnx@7330ab7` | 6 788 069 | `af9a0a4f…ee2d9c92` | Apache-2.0 / Apache-2.0 | 7 MB | **Fase 1** |
| PP-LCNet_x0_25_textline_ori | Línea 0/180 | HF `…_textline_ori_onnx@aea1f18` | 1 019 454 | `94a6a0a0…ff2ff3` | Apache-2.0 | 0,96 MB | Fase 3 |
| PP-OCRv6_tiny_det | Detección de texto | HF `PP-OCRv6_tiny_det_onnx@2ba1506` | 1 780 590 | `193bab7a…fb19f8` | Apache-2.0 | 1,9 MB | Fase 2 |
| PP-OCRv6_tiny_rec | Reconocimiento (49 idiomas) | HF `PP-OCRv6_tiny_rec_onnx@2612ab3` | 4 462 639 | `9ef676d6…91563e6` | Apache-2.0 | 4,4 MB | Fase 2 |
| PP-OCRv5_mobile_det | Referencia | HF `PP-OCRv5_mobile_det_onnx@e6f4fa8` | 4 826 518 | `a4319856…7b6e61d`* | Apache-2.0 | — | Solo comparación |
| PP-OCRv5 latin rec (`.ort`) | Referencia latina | makeacopy `a72a7cf` | 8 149 136 | `5bb93e0f…efda` | Apache-2.0 | — | Solo comparación |
| PP-DocLayout-S | Layout | HF `PaddlePaddle/PP-DocLayout-S` (solo formato Paddle) | 4 804 904 (repo) | — | Apache-2.0 | 4,83 MB | Fase 3; no hay ONNX oficial (`…_onnx` da 401): hay que convertirlo con paddle2onnx |
| UVDoc | Rectificación no lineal | HF `UVDoc_onnx@3bcf535` | 31 684 150 | `54cab30d…20e63d6` | Apache-2.0 (port de PaddleX; el original es MIT) | 30,3 MB | Fase 4, solo Avanzado |
| Silero VAD v5 | Actividad vocal | GitHub `snakers4/silero-vad@v5.0` | 2 313 101 | `6b99cbfd…74396` | MIT | 2,2 MB | Fase 5 |
| Silero VAD v4 | Actividad vocal | GitHub `@v4.0` | 1 807 522 | `a35ebf52…5af28` | MIT | 0,64–1,7 MB | Alternativa |
| RNNoise | Ruido (48 kHz) | `xiph/rnnoise`; los pesos se bajan aparte | sin medir | — | BSD-3 | variable | Fase 5, opcional y solo sobre una copia |
| Whisper tiny multilingüe int8 | Transcripción | HF `csukuangfj/sherpa-onnx-whisper-tiny` | 12,9 MB + 89,9 MB (publicado) | — | MIT / MIT; export Apache-2.0 | "variable" | Fase 6, descarga del modo Avanzado |
| Pyannote segmentation 3.0 | Segmentación de hablantes | HF `csukuangfj/sherpa-onnx-pyannote-segmentation-3-0` | 5,99 MB (int8: 1,54 MB, publicado) | — | MIT (con descarga restringida en el original) | 6 MB | Fase 6 |
| WeSpeaker ResNet34 | Huella de hablante | release `speaker-recongition-models` de sherpa | sin medir | — | Apache-2.0 / CC-BY-4.0 por VoxCeleb (a confirmar) | 26,5 MB | Fase 6: preferir 3D-Speaker CAM++ (Apache-2.0) |

\* Los sha256 completos están en `/tmp/entropia-ml/models/manifest.json`, generado por `fetch_models.py`, y se copian al catálogo de la app.

### Alternativas investigadas y descartadas

| Alternativa | Por qué no |
|---|---|
| FairScan segmentation (DeepLabV3+, 4,7 MB TFLite) | **GPLv3** en código y pesos: obligaría a cambiar la licencia de EntropIA |
| DocTr++, DocGeoNet | Licencias no comerciales |
| DocRes (MIT) | Modelo generalista grande; además restaura, y eso puede inventar información (S6) |
| GCDRNet (sombras) | Pesos MIT, pero solo hay port de escritorio; la corrección de sombras se evalúa en la fase 4 como versión derivada |
| `u2netp.tflite` (TileOCR) | Sin procedencia ni licencia |
| MIDV-500/2019, DocCornerDataset | Datos "solo para investigación" |
| Vosk español pequeño (40 MB, Apache-2.0) | Otro motor (Kaldi) |
| Canary-180m-flash (CC-BY-4.0, con español) | 182 M de parámetros: se reevalúa en la fase 6 junto a Whisper base |
| Parakeet TDT 0.6B v3 | 600 M de parámetros |
| Handwriting OCR liviano y permisivo | No se encontró ninguno: es un hueco |

## 4. Resultados de la fase 0

**Todas las cifras son de escritorio (x86-64, ORT 1.32 en Python u OpenJDK 17). No son medidas del teléfono:** sirven para ordenar los candidatos y acotar la memoria.

### Latencia y memoria (`bench_latency.py`)

| Modelo (entrada) | Carga | p50, 1 hilo | p50, 2 hilos | RAM adicional |
|---|---:|---:|---:|---:|
| DocQuadNet-256 (256²) | 22 ms | 30,6 ms | 19,5 ms | 43 MB |
| PP-LCNet doc_ori (224²) | 33 ms | 3,6 ms | 2,7 ms | 41 MB |
| PP-LCNet textline_ori (8×80×160) | 15 ms | 5,1 ms | 3,0 ms | 22 MB |
| PP-OCRv6 tiny det (960×736) | 29 ms | 75,9 ms | 43,0 ms | 142 MB |
| PP-OCRv5 mobile det (960×736) | 43 ms | 306,1 ms | 169,1 ms | 229 MB |
| PP-OCRv6 tiny rec (8×48×320) | 33 ms | 34,4 ms | 18,3 ms | 60 MB |
| PP-OCRv5 latin rec (8×48×320) | 27 ms | 204,4 ms | 140,5 ms | 82 MB |
| UVDoc (712×488) | 94 ms | 335,0 ms | 200,4 ms | 117 MB |
| Silero VAD v5 (512 muestras = 32 ms) | 31 ms | 0,07 ms | 0,08 ms | 29 MB |

### Calidad: clásico contra neuronal (`make_synthetic.py`, `run_neural.py`, `EvalHarnessTest.kt`, `score.py`)

Conjunto: 120 fotos **sintéticas** con verdad exacta (diario a varias columnas, expediente mecanografiado, letra cursiva, papel amarillento, sellos, notas al margen, numeración en las esquinas). Tienen perspectiva, tres fondos (madera, oscuro con objetos, mesa clara), sombras, desenfoque, dedos en 36 de ellas y rotaciones en 60. Veinte usan como textura dos escaneos de dominio público de cartas en español de 1773 y del siglo XIX (Wikimedia Commons). El clásico es el código de producción, ejecutado en la JVM.

| Método | Detección | IoU | Pérdida de contenido | Orientación (aciertos / cobertura) |
|---|---:|---:|---:|---:|
| Clásico | 0,667 | 0,982 | 0,017 | 0,761 / 0,592 |
| DocQuad (confianza ≥ 0,5) + PP-LCNet | 0,333 | 0,974 | 0,021 | 0,908 / 1,000 |
| H1: neuronal primero, clásico de respaldo | 0,683 | 0,979 | 0,017 | — |
| H2: clásico primero, neuronal si falla | 0,683 | 0,981 | 0,017 | — |
| Orientación: clásico primero, PP-LCNet si se abstiene | — | — | — | 0,808 / 1,000 |

- **Fondo claro parecido al papel:** el clásico detecta 0 de 40 y DocQuad 2 de 40. Es el caso difícil de verdad, y ninguno lo resuelve.
- **Pérdida de contenido** (área de la página recortada de más, la métrica crítica para notas al margen): 1,7 % en el clásico y en H2. Con confianza ≥ 0,9, DocQuad baja al 0,9 %, pero detecta solo el 8 %.
- **DocQuad está fuera de su dominio con imágenes sintéticas:** su confianza mediana es 0,19 y la regla `LOW_PEAK_MARGIN` se dispara en todas. No es una prueba en contra de DocQuad: es falta de evidencia a favor.

### Qué no se pudo medir y por qué

- **Teléfono:** no hay ningún dispositivo conectado. Quedan para T8 la RAM real, la latencia en gama baja, media y alta, la energía, la temperatura, GPU y NPU, y la estabilidad con capturas consecutivas.
- **Fotos reales con esquinas anotadas:** no hay ningún conjunto pequeño y permisivo. SmartDoc 2015 (CC-BY) tiene 24 889 cuadros de video en varios GB y sin papel antiguo. Hacen falta entre 30 y 50 fotos propias de archivo, anotadas.
- **CER/WER:** van en las fases 2 y 6.
- **Tamaño del APK con la compilación reducida:** bloqueado (ver «Bloqueos»).

## 5. Decisiones

| ID | Decisión | Evidencia | Alternativa descartada |
|---|---|---|---|
| D1 | ONNX Runtime como único motor, CPU con 2 hilos | §2; MakeACopy; sherpa-onnx | Paddle Lite, LiteRT, NCNN, MNN |
| D2 | AAR oficial 1.32.0 ahora; compilación reducida cuando vuelva la fuente | §2; repo con 404 | Bajar `.so` en tiempo de ejecución (las políticas de Play y F-Droid lo prohíben; W^X) |
| D3 | La dependencia de ORT se puede apagar con una propiedad de Gradle; sin ORT, la app es la de hoy | El pedido exige funcionar sin modelos | Dos apps separadas |
| D4 | Modelos descargables, nunca dentro del APK; revisión fijada, sha256, reanudación y borrado | S4 | Incluirlos en los assets (+30 MB) |
| D5 | Orientación por acuerdo: el modelo se aplica si coincide con el clásico, o si el clásico se abstiene y el modelo tiene ≥ 0,90; ante un desacuerdo, no se rota (revisada el 2026-11-26 con fotos reales; la versión anterior era «neuronal primero, ≥ 0,30» y tenía el softmax doble) | 0 rotaciones erróneas en 137 imágenes | Neuronal primero; clásico primero (17 errores en el sintético) |
| D6 | Esquinas en modo Inteligente: recortar solo cuando el clásico (≥ 0,60) y DocQuad (≥ 0,5) coinciden (IoU ≥ 0,80), con un cuadrilátero que contiene a los dos; si no coinciden, no se recorta. El modo Clásica no cambia (revisada el 2026-11-26 con el archivo histórico; antes, «DocQuad no se integra») | 269 imágenes: recortes que pierden más del 3 % bajan de 87 a 1; pérdida en los bordes de 16,3 % a 0,6 % | Clásico solo; DocQuad solo; neuronal primero |
| D7 | Estrategia: activación selectiva por paso, según los datos. Neuronal primero donde gana (orientación); clásico primero donde gana (esquinas) | §4 | Una sola estrategia para todo |
| D8 | Procedencia: cada paso automático registra el motor (clásico u ONNX), el id del modelo, la versión, el sha256, los parámetros y la confianza, en `edit_state.edit_json` | S6 | Cambiar `package-v1` ahora (exige el proceso de contrato) |
| D9 | Sin restauración generativa; las ediciones neuronales siempre son derivadas y reversibles | S6 | DocRes |
| D10 | Audio: los análisis leen una copia decodificada en memoria y producen marcadores sugeridos; nunca tocan el ADTS | S6 | Filtrar en el camino de grabación |
| D11 | Privacidad: la descarga solo revela la IP a Hugging Face o GitHub; también se puede instalar un modelo desde un archivo, sin red | S4 | — |

## 6. Bloqueos

- **B1 Fuente de ONNX Runtime:** el 2026-11-26, `https://github.com/microsoft/onnxruntime` y la API (`/repos/microsoft/onnxruntime`) responden 404. Esto impide la compilación reducida (`scripts/ml-bench/build_ort_minimal.sh`). Ya se convirtieron los modelos a `.ort` y se generó la lista de operadores: el paso que falta es compilar. No se usan espejos no oficiales.
- **B2 Dispositivo:** no hay ningún teléfono por adb (T8).

## 7. Plan de implementación

| Fase | Contenido | Criterio para integrarlo | Estado |
|---|---|---|---|
| 0 | Auditoría, inventario, benchmark de escritorio, evaluación sintética | — | Hecha (falta el teléfono) |
| 1a | Catálogo y gestor de modelos: descarga reanudable y cancelable, sha256, borrado, espacio, instalación desde archivo | Tests JVM | Hecha |
| 1b | Motor ORT con carga diferida y liberación; clasificador PP-LCNet; integración en `AutoCorrect` con procedencia | Igualar o superar al clásico en la evaluación; prueba en el teléfono | Hecha en escritorio; falta el teléfono |
| 1c | Modos Clásica, Inteligente y Avanzada; pantalla de modelos en Ajustes | Sin cambios en la pantalla de captura | Hecha; falta el teléfono |
| 1d | DocQuad como respaldo (H2) en el editor de esquinas | Ganancia en 30 a 50 fotos reales de archivo | En espera de fotos |
| 2 | OCR con PP-OCRv6 tiny en una versión derivada (texto con cajas) | CER en español mejor que v5 latin en el mismo conjunto | Pendiente |
| 3 | PP-DocLayout-S (convertido) y textline_ori | mAP en diarios y expedientes; tiempo | Pendiente |
| 4 | Calidad de captura (desenfoque y reflejos, heurísticos), detector de curvatura y UVDoc selectivo | Rectas del texto y CER antes y después | Pendiente |
| 5 | Silero VAD: marcadores sugeridos; RNNoise solo para una copia de escucha | Falsos marcadores por hora | Pendiente |
| 6 | Whisper y diarización como descargas del modo Avanzado | WER y DER en entrevistas en español; RAM y temperatura en 2 h | Pendiente |

### Medidas en el teléfono (Galaxy S22, Snapdragon 8 Gen 1, Android 16, 7,4 GB)

Medido con `scripts/ml-bench/device/run_manual_bench.sh` y el test instrumentado `MlDeviceBenchTest`. Se instala solo el paquete de prueba y nunca se toca la app.

| Modelo | Carga | p50, 1 hilo | p50, 2 hilos | p50, 4 hilos |
|---|---:|---:|---:|---:|
| PP-LCNet doc_ori | 20 ms | 14,2 ms | 10,0 ms | 7,0 ms |
| PP-LCNet, ruta completa de la app (preproceso incluido) | — | — | 31,9 ms | — |
| DocQuadNet-256 | 21 ms | 66,1 ms | 47,8 ms | 28,3 ms |
| PP-OCRv6 tiny det (960×736) | 21 ms | 242 ms | 154 ms | 103 ms |
| PP-OCRv6 tiny rec (8×48×320) | 21 ms | 92 ms | 63 ms | 41 ms |
| UVDoc (712×488) | 60 ms | 804 ms | 565 ms | 333 ms |
| Silero VAD v5 (32 ms de audio) | 53 ms | 0,3 ms | 0,3 ms | 0,2 ms |

- **Pipeline clásico:** tarda entre 0,5 y 11,5 s por foto real de 12,5 MP; casi todo el tiempo se va en la búsqueda del enderezado. El modelo de orientación suma entre 50 y 500 ms.
- **50 correcciones seguidas:** 0 fallas. La memoria (PSS) llegó como máximo a 191 MB. La batería pasó de 29,9 °C a 30,1 °C, con estado térmico `NONE` de principio a fin.
- **NNAPI y XNNPACK:** funcionan en el S22. Con NNAPI, PP-LCNet tarda 15,7 ms y DocQuad 114 ms, así que no mejoran a la CPU. Siguen fuera de producción.
- **APK:** `libonnxruntime.so` en arm64 pesa 36 307 784 B.
- **Pendiente:** no hay equipos de gama baja ni media para medir.

### Fotos reales (17 capturas de campo con el S22)

La verdad de referencia sale de las ediciones aceptadas en la app, revisadas a ojo y corregidas a mano donde hacía falta. Se excluyeron 6 fotos, con su motivo. Las imágenes no están en el repositorio.

| Esquinas | Detección | IoU | Pérdida de contenido |
|---|---:|---:|---:|
| Clásico | 0,941 | 0,920 | 0,064 |
| DocQuad (confianza ≥ 0,5) | 0,706 | 0,874 | 0,032 |
| H2 (DocQuad solo si el clásico falla, confianza ≥ 0,3) | 1,000 | 0,910 | 0,060 |

D6 se mantiene: DocQuad solo rescata 1 foto de 17 y empeora el IoU.

**Error encontrado y corregido.** La salida `fetch_name_0` de PP-LCNet ya es una probabilidad: suma 1 y su máximo típico es 0,9. El código le aplicaba otro softmax, que comprimía el máximo a alrededor de 0,45. Por eso el umbral de 0,30 no filtraba nada. Con probabilidades verdaderas:

| Política de orientación | Sintético (120): aplicadas / erróneas | Real (17): aplicadas / erróneas |
|---|---:|---:|
| Solo clásico | 71 / **17** | 15 / 0 |
| Neuronal primero, ≥ 0,90 | 64 / 0 | 15 / 0 |
| Clásico primero, neuronal si se abstiene | 76 a 78 / **17** | 16 / 0 |
| **Acuerdo, ≥ 0,90 (elegida)** | **57 / 0** | **16 / 0** |

Una rotación errónea es peor que no rotar (S6). Por eso **D5 cambia**: la rotación del modelo se aplica solo cuando coincide con la clásica, o cuando el clásico se abstiene y el modelo tiene al menos 0,90. Ante un desacuerdo se conserva la orientación original.

### Archivo histórico (colecciones reales de EntropIA Lite/Pro)

Muestra de 63 imágenes de 17 colecciones: boletines de huelga, volantes, recortes de diario, resoluciones con sellos y firmas, y libros encuadernados. A partir de ella se armaron tres conjuntos: 315 versiones rotadas y degradadas, 108 fotos sintéticas con geometría exacta (fondos CC0, sombras, ruido y dedos) y 24 fotos reales con las esquinas marcadas a mano. Las imágenes quedan fuera del repositorio; se reconstruyen con `scripts/ml-bench/hist_synth.py`.

- **Orientación (política de acuerdo, ≥ 0,90):** 78 rotaciones aplicadas con una precisión de 0,940. Los 5 errores salen de una sola imagen de 480 px. Cuando no encuentra la página, no rota.
- **Esquinas:** en fotos reales de archivo, el clásico se mete dentro del bloque de texto con confianza alta: IoU 0,676, pérdida de contenido 30,3 % y pérdida en la banda del borde 53,5 %. DocQuad, cuando se anima, pierde 7,5 % (cifras corregidas tras la revisión de `hist_eval.py`, que medía las fotos reales sobre un lienzo equivocado).

| Política de esquinas (4 conjuntos, 269 imágenes) | Recortes con pérdida > 3 % | Pérdida en los bordes | Recortes buenos |
|---|---:|---:|---:|
| Clásico como hoy | 87 | 16,3 % | 54,6 % |
| Acuerdo con contorno exterior (análisis) | 4 | 1,1 % | 21,9 % |
| Acuerdo, ruta de producción en Kotlin | **1** | **0,6 %** | 7,8 % |

El recorte del modo Inteligente usa ahora la política de acuerdo (D6). Cuando el sistema duda, deja la foto entera para que el usuario recorte a mano.

**Recomendación pendiente de decisión:** el modo Clásica, que es el predeterminado, sigue recortando con el clásico solo. En material de archivo, eso recorta contenido en una de cada tres fotos. Habría que considerar subir su umbral o dejar de recortar automáticamente sin el modelo.

### Fase 1 implementada

- **Ajustes** (`ml.mode`, `ml.docOrientation`):
  - `ml.mode` vale `classic` (por defecto, igual que hoy), `smart` o `advanced`.
  - Lo automático o manual sigue siendo el interruptor existente `autocorrect.documents`.
- **Comandos del plugin:** `list_models`, `download_model`, `cancel_model_download`, `delete_model`, `install_model_from_file` (SAF, sin red) y `models_usage`.
- **Modelos:**
  - se guardan en `noBackupFilesDir/models/<id>/<versión>/`;
  - el sha256 se verifica antes de habilitarlos y otra vez al abrir la sesión;
  - las sesiones se liberan tras un tiempo sin uso.
- **Procedencia:**
  - va en `edit_state.edit_json.processing.orientation`, con fuente, modelo, versión, sha256 y probabilidad;
  - sobrevive a una edición manual posterior;
  - `edit_state` es local al teléfono, así que `package-v1` no cambia y Lite y Pro siguen importando igual.
- **Pantallas:** ninguna pantalla de captura cambió. Los modos y la pantalla «Modelos» viven en Ajustes.
- **Avisos de la revisión:** el redimensionado de Kotlin ahora reproduce el `BILINEAR` de Pillow. La diferencia de probabilidad contra Python en las 4 páginas de control bajó de 0,0029 a 0,0000.

## 8. Registro de cambios de este documento

- 2026-11-26: versión inicial (fase 0).
- 2026-11-26: fase 1 (1a, 1b y 1c) implementada y probada en escritorio; revisión nativa aprobada.
- 2026-11-26: evaluación con el archivo histórico y D6 revisada (recorte por acuerdo con DocQuad en el modo Inteligente).
- 2026-11-26: medidas en el S22, evaluación con fotos reales, corrección del softmax doble y D5 revisada (política de acuerdo, ≥ 0,90).
