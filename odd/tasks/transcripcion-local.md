# Transcripción y diarización locales (T7, fase de transcripción)

Elegir con números los modelos para transcribir entrevistas en español y separar hablantes en el teléfono, antes de integrar nada en la app. Primero medición en escritorio; integración y pruebas en el S22 son tareas posteriores.

## Specs
- S1 Comparar la transcripción: «podras compararlo con este Moonshine Tiny ES + diarización ??». Candidatos: Moonshine streaming tiny-es (`moonshine-ai/moonshine-streaming-tiny-es`, MIT) contra Whisper multilingüe tiny, base y small (MIT), en español.
- S2 Comparar la diarización (separación de hablantes): pyannote segmentation 3.0 con WeSpeaker ResNet34 y pyannote segmentation 3.0 con 3D-Speaker, por sherpa-onnx, con Silero VAD donde haga falta.
- S3 Métricas: transcripción con WER (y CER) por set, velocidad (factor de tiempo real en CPU de escritorio, con hilos fijos), tamaño en disco y memoria pico; diarización con DER (con y sin collar de 0,25 s), error de cantidad de hablantes y velocidad.
- S4 Datos: públicos con transcripción de referencia (FLEURS es_419; otros sets libres en español si están disponibles sin registro); entrevistas sintéticas de 2 a 3 hablantes de FLEURS alternándose con pausas y la referencia de quién habla y cuándo. Si el usuario aporta una entrevista real anotada, se suma como set aparte. Los datos quedan en `/tmp/entropia-ml/asr/`, nunca en el repo.
- S5 Licencias: solo modelos con licencia apta para uso comercial (MIT o Apache-2.0). Queda afuera `moonshine-ai/moonshine-es` (no streaming, Moonshine Community License). Pyannote segmentation 3.0 es MIT con descarga restringida.
- S6 Sin cambios en la app: esta fase solo agrega scripts de medición en `scripts/ml-bench/`; el informe propone el par ganador y los riesgos de integración (choque de ONNX Runtime de sherpa-onnx con el de la app, L3 de modelos-neuronales-locales).

## Tasks
| ID | Tarea | Specs | Ruta | Estado | Commit |
|---|---|---|---|---|---|
| T1 | Bench de transcripción: Moonshine streaming tiny-es vs Whisper tiny/base/small sobre FLEURS es_419 y las entrevistas sintéticas | S1, S3, S4, S5, S6 | worker | hecha | ver git log |
| T2 | Bench de diarización: entrevistas sintéticas con referencia; pyannote 3.0 + WeSpeaker vs + 3D-Speaker | S2, S3, S4, S5, S6 | worker | hecha | ver git log |
| T3 | Informe y elección con el usuario | S1–S6 | parent | hecha: Moonshine + VAD + pyannote/WeSpeaker | ver git log |
| T4 | Medir en el S22 la combinación elegida (velocidad, memoria) antes de integrar | S3 | worker + usuario | pendiente | — |

## Log
- L1 El usuario: «T7: transcripción de entrevistas, en que modelo habiamos quedado??» — luego: «podras compararlo con este Moonshine Tiny ES + diarización ??» — y, tras la propuesta (Moonshine streaming tiny-es MIT vs Whisper tiny/base/small; pyannote + WeSpeaker vs 3D-Speaker; FLEURS + entrevistas sintéticas; sumar una entrevista real si aparece): «arrancá».
- L2 Verificado en la web (2026-12-08): `moonshine-ai/moonshine-streaming-tiny-es` existe (27 M parámetros, export ONNX de terceros verificado en FLEURS es_419); los modelos streaming de Moonshine son MIT; los no streaming en idiomas distintos del inglés siguen bajo la Moonshine Community License; sherpa-onnx soporta Moonshine v2 en español.
- L3 T2 (diarización, 24 entrevistas sintéticas de FLEURS es_419, 20 de evaluación, CPU 4 hilos): pyannote 3.0 + WeSpeaker ResNet34 con umbral automático 0,65 → DER 0,291 con collar 0,25 (0,265 si se conoce la cantidad de hablantes), cantidad de hablantes exacta en 85 %, RTF 0,54, 269 MB; con 3D-Speaker ERes2Net → DER 0,304 (0,278), 75 %, RTF 0,58, 409 MB. Casi todo el error es voz no detectada al comienzo de cada turno (sin falsas alarmas). Ojo: los hablantes de referencia salen de agrupar voces con Titanet (FLEURS no trae identidad de hablante), así que el DER absoluto tiene ruido; el orden WeSpeaker > 3D-Speaker es lo firme.
- L4 T1 (transcripción, CPU 4 hilos, int8): FLEURS es_419 WER normalizado: Moonshine tiny-es 0,066 (n=908), Whisper small 0,058 (n=300), base 0,122 (n=407), tiny 0,217 (n=30). Audio largo con VAD Silero: Moonshine 0,086, small 0,062, base 0,123, tiny 0,226. Turnos principales de las entrevistas: small 0,059, Moonshine 0,082. Tamaño int8: Moonshine 50 MB, tiny 103, base 160, small 375. Memoria pico (60 s): 444 / 541 / 765 / 1460 MB. RTF: Moonshine ~0,05–0,08, small ~0,5. Sin VAD todos inventan texto en silencio (Moonshine frases en bucle, Whisper «[Música]»); con VAD, 0/3. Moonshine colapsa con tramos de más de ~80 s (WER 0,61): hay que cortar en pausas (≤ 30 s) y usar el codificador de ventana deslizante. Los números escritos en cifras duplican el error en todos los modelos.
- L5 Primer intento del worker de T1 se trabó 30 min en un comando largo; se retomó con corridas de ≤ 10 min reanudables y terminó.
- L6 El usuario eligió: «Moonshine + VAD + pyannote/WeSpeaker (Recomendado)»; siguiente paso: «Medir en el S22 primero (Recomendado)»; revisión nativa de los scripts: «Sí, revisalos» (en 2 tramos: diarización c656fc4, transcripción bc7b0bf..75bf039). T4.
