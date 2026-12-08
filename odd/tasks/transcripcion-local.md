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
| T1 | Bench de transcripción: Moonshine streaming tiny-es vs Whisper tiny/base/small sobre FLEURS es_419 y las entrevistas sintéticas | S1, S3, S4, S5, S6 | worker | en curso | — |
| T2 | Bench de diarización: entrevistas sintéticas con referencia; pyannote 3.0 + WeSpeaker vs + 3D-Speaker | S2, S3, S4, S5, S6 | worker | en curso | — |
| T3 | Informe y elección con el usuario | S1–S6 | parent | pendiente | — |

## Log
- L1 El usuario: «T7: transcripción de entrevistas, en que modelo habiamos quedado??» — luego: «podras compararlo con este Moonshine Tiny ES + diarización ??» — y, tras la propuesta (Moonshine streaming tiny-es MIT vs Whisper tiny/base/small; pyannote + WeSpeaker vs 3D-Speaker; FLEURS + entrevistas sintéticas; sumar una entrevista real si aparece): «arrancá».
- L2 Verificado en la web (2026-12-08): `moonshine-ai/moonshine-streaming-tiny-es` existe (27 M parámetros, export ONNX de terceros verificado en FLEURS es_419); los modelos streaming de Moonshine son MIT; los no streaming en idiomas distintos del inglés siguen bajo la Moonshine Community License; sherpa-onnx soporta Moonshine v2 en español.
