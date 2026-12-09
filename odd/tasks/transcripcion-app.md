# Transcripción de entrevistas en la app

Integra en la app la combinación medida en `odd/tasks/transcripcion-local.md` (Moonshine streaming tiny-es int8 + Silero VAD v5 + pyannote segmentation 3.0 con WeSpeaker ResNet34), todo en el teléfono, sobre el ONNX Runtime 1.32.0 que ya usa la app.

## Specs
- S1 Pedido: «vamos con Integrar la transcripción en la app: Moonshine + VAD + separación de hablantes, empezando por la revisión pendiente.»
- S2 Decisiones del usuario: cuándo — «Con un botón «Transcribir» (Recomendado)» (a pedido, en segundo plano con progreso); hablantes — «Opcional al transcribir (Recomendado)» (casilla «Separar hablantes»); consentimiento — «No: es local, no sale del teléfono (Recomendado)» (sin permiso nuevo; el permiso «Autoriza transcripción con servicio externo (AssemblyAI)» sigue siendo solo para servicios externos).
- S3 Modelos: Moonshine streaming tiny-es int8 (los cinco grafos ONNX y `tokenizer.json` medidos en el bench), Silero VAD v5, pyannote segmentation 3.0 y WeSpeaker ResNet34 (exports ONNX de k2-fsa). Entran al catálogo de modelos con URL fija, tamaño y sha256, descargables e instalables desde archivo, con sus licencias (MIT/Apache-2.0) en «Licencias de terceros». Corren con el ORT de la app: sin sherpa-onnx ni una segunda copia de ORT.
- S4 Proceso: el audio de la entrevista (AAC ADTS 48 kHz mono) se decodifica a PCM 16 kHz mono por tramos, nunca el archivo entero en memoria; Silero VAD decide los tramos con voz (el silencio no produce texto); tramos de 30 s como máximo para Moonshine (colapsa con más de ~80 s); codificador de ventana deslizante; el tamaño del vocabulario sale de la forma de los logits (aviso R3-006 del runner). Con «Separar hablantes», segmentación pyannote + huellas WeSpeaker + agrupamiento con umbral 0,65, con el mismo resultado que sherpa-onnx en las entrevistas del bench.
- S5 Resultado: una transcripción por entrevista con segmentos (inicio y fin en ms, texto, hablante opcional), modelos usados (id, versión, sha256), si se separaron hablantes y la fecha. Como `ocr_text`, no cambia la revisión del ítem ni su digest. Volver a transcribir reemplaza la anterior previa confirmación.
- S6 Pantalla de la entrevista: botón «Transcribir» y casilla «Separar hablantes»; progreso y cancelar; sigue con la pantalla apagada (servicio en primer plano); visor con tiempos y hablantes, tocar un segmento lleva el reproductor a ese momento; copiar el texto; si faltan modelos, avisa y lleva a Modelos.
- S7 Exportación: campo opcional nuevo `transcript` en los ítems de entrevista del paquete v1 (aditivo, fuera del digest, con esquema, especificación, ejemplos válidos e inválidos y validador; `recognized_text` sigue prohibido en entrevistas); en la exportación para PC, `transcripción.txt` junto al audio.
- S8 Verificación: paridad de Kotlin con el bench de escritorio (mismo WER en la muestra FLEURS; DER cercano al del bench en las entrevistas sintéticas), tests de Kotlin, vitest, cargo y spec, E2E con el tag `interview`, y prueba en el S22 con permiso del usuario.

## Tasks
| ID | Tarea | Specs | Ruta | Estado | Commit |
|---|---|---|---|---|---|
| T1 | Catálogo de los 4 modelos + motores Kotlin de Silero VAD y Moonshine sobre OnnxEngine, con tokenizador y paridad | S3, S4, S8 | worker | en curso | — |
| T2 | Decodificador AAC ADTS → PCM 16 kHz mono por tramos (Kotlin) | S4, S8 | worker | en curso | — |
| T3 | Motor Kotlin de separación de hablantes (pyannote + WeSpeaker + agrupamiento) con paridad contra sherpa | S4, S8 | worker | en curso | — |
| T4 | Base (esquema v6 `transcript`) + comandos Rust + exportación (paquete v1 `transcript`, PC `transcripción.txt`) + especificación | S5, S7, S8 | worker | en curso | — |
| T5 | Trabajo de transcripción: servicio en primer plano, comandos del plugin, progreso y cancelación, une T1–T3 y guarda con T4 | S4, S5, S6 | worker | pendiente | — |
| T6 | Pantalla: botón, casilla, progreso, visor, copiar, textos es/en, licencias | S2, S6 | worker | pendiente | — |
| T7 | E2E `interview`, prueba en el S22, versión | S8 | parent + usuario | pendiente | — |

## Log
- L1 El usuario: «vamos con Integrar la transcripción en la app: Moonshine + VAD + separación de hablantes, empezando por la revisión pendiente.»
- L2 Decisiones (ask_user_question): «Con un botón «Transcribir» (Recomendado)»; «Opcional al transcribir (Recomendado)»; «No: es local, no sale del teléfono (Recomendado)»; «Revisar solo el programa de Moonshine (Recomendado)».
- L3 Revisión del runner C++ de Moonshine (review-7e6fd7656fb0a884): aprobada. Avisos que aplican al port a Kotlin: R3-004 (un WAV truncado se acepta con ceros), R3-006 (vocabulario fijo 12288: tomarlo de la forma de los logits), R3-008 (la paridad con el escritorio solo estaba afirmada: probarla). Rama del bench subida a main (1c54d44).
- L4 Exploración: graba AAC ADTS 48 kHz mono 128 kbps (RecordingService.kt:767-771); no hay decodificador de audio ni VAD en la app; OnnxEngine con ORT 1.32.0; patrón de OCR (cola, `ocr_text` fuera del digest, exportación) para copiar; el paquete v1 prohíbe `recognized_text` en entrevistas; SCHEMA_VERSION=5.
