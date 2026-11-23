# Fase 0: prueba técnica de EntropIA App

Probar en un teléfono Android real lo más incierto del plan antes de cerrar el formato del paquete: grabación larga, recuperación tras un corte, cámara, zip grande, exportación y backup.
Plan completo: `PLAN.md`, sección «Fase 0: prueba técnica». Rama: `feat/fase-0-prueba-tecnica`.

## Specs

- S1: «Android primero, iOS después (recomendado)»
- S2: «Paquete de archivo (recomendado)»
- S3: «Captura + edición básica (recomendado)»
- S4: «Consentimiento oral al inicio del audio»
- S5: «Lo instalás vos por línea de comandos (recomendado)». Opción elegida, textual: «Bajo las herramientas de Google a ~/Android/Sdk e instalo platform-tools, plataforma, build-tools y NDK. Vos aceptás las licencias con `sdkmanager --licenses`.»
- S6: Dispositivo: «lo que consideres más práctico»
- S7: «pasemos a la app movil»
- S8: Fase 0 de `PLAN.md` (líneas 248-270), textual:
  - S8a: «Una app Tauri 2 compilada desde Linux corre en ese teléfono.»
  - S8b: «Grabación de 2 horas con la pantalla apagada, sin cortes, con un servicio en primer plano, en AAC-LC. Medir batería y tamaño.»
  - S8c: «**Corte a mitad de grabación:** si la app se cierra, se recupera lo grabado hasta el corte.»
    - «Al recuperar, la app recorre el archivo y lo corta en la última trama completa; una trama a medias se descarta.»
    - «Medir la pérdida máxima.»
    - «Al reanudar, la continuación se agrega a ese mismo archivo (en ADTS, unir tramas completas basta).»
    - «Verificar que el archivo unido se reproduce entero en Lite y en Pro, también después de la unión, que `duration_ms` coincide en los dos lados, y que los marcadores caen en su lugar.»
    - «Candidatos: AAC-LC en ADTS (`.aac`) y Opus en Ogg. Un `.m4a` sin cerrar no se puede reproducir sin herramientas de reparación, así que queda descartado para grabar.»
  - S8d: «**Cámara:** comparar CameraX dentro de la app, la cámara del sistema y el escáner de documentos de ML Kit. Criterios:»
    - «funciona sin red desde el primer uso;»
    - «entrega el original sin procesar;»
    - «guarda en JPEG, no en HEIC;»
    - «controla los datos de ubicación;»
    - «resolución y peso por foto: fijar un tope por defecto, dentro de los 100 megapíxeles del contrato.»
  - S8e: «Generar en el teléfono un zip de más de 4 GiB (Zip64), con el sha256 de cada archivo, sin que crezca la memoria.»
  - S8f: «Compartir ese zip con la hoja de compartir de Android y guardarlo en una carpeta elegida por el usuario. Medir el espacio extra que pide exportar.»
  - S8g: «El backup automático no se lleva nada (probar con `adb shell bmgr`).»
  - S8h: «Resultado: una nota corta con las medidas y las decisiones de formato de audio, cámara y resolución. Esas decisiones entran en la fase 1.»

## Tasks

| ID | Qué | Specs | Ruta | Estado | Commit |
|---|---|---|---|---|---|
| T1 | Entorno Android: herramientas de línea de comandos en `~/Android/Sdk`, licencias aceptadas por el usuario, platform-tools, plataforma, build-tools, NDK, targets de Rust para Android y `scripts/android-env.sh` | S5 | inline + usuario (licencias) | en curso | — |
| T2 | Esqueleto: workspace pnpm y app Tauri 2 + Svelte 5 en `apps/mobile`, que compila en escritorio | S1, S7, S8a | worker | pendiente | — |
| T3 | Android: `tauri android init`, build e instalación en el teléfono por USB | S1, S6, S8a | inline + usuario (teléfono) | pendiente | — |
| T4 | Grabación larga en un servicio en primer plano, AAC-LC; medir batería y tamaño | S4, S8b | por definir | pendiente | — |
| T5 | Corte y recuperación: truncado en la última trama, reanudación, pérdida máxima y verificación en Lite y Pro | S8c | por definir | pendiente | — |
| T6 | Comparación de cámaras con los criterios de S8d | S3, S8d | por definir | pendiente | — |
| T7 | Zip64 de más de 4 GiB con sha256, memoria plana | S2, S8e | por definir | pendiente | — |
| T8 | Compartir y guardar el zip; espacio extra | S2, S8f | por definir | pendiente | — |
| T9 | Backup automático excluido, probado con `adb shell bmgr` | S8g | por definir | pendiente | — |
| T10 | Nota de resultados con medidas y decisiones para la fase 1 | S8h | inline | pendiente | — |

## Log

- L1 (pedido original, textual): «quiero que armes un plan para desarrollar una app para captura de fotos y audio (entrevistas) en /home/agustin/OpenCode/EntropIA-App/ como aprte del Stack de EntropIA, la idea es que los usuarios de entropIA peudan hacer el proceso de digitalizacion de iamgenes y audio dentro del stack desde la app y luego pasarlo a EntropIA Lite o Pro Repo de la app: /home/agustin/OpenCode/EntropIA-App/ ¿se entiende??»
- L2: Decisiones del plan, textuales: «Android primero, iOS después (recomendado)»; «Paquete de archivo (recomendado)»; «Captura + edición básica (recomendado)»; «Consentimiento oral al inicio del audio».
- L3: El plan pasó tres Judgment Day; cada ronda se resolvió en `PLAN.md`. Registro: Engram #4605.
- L4 (textual): «anotá los cambios sugeridos para entropia lite y pro en engram y pasemos a la app movil». Los cambios para Lite/Pro quedaron en Engram #4606 (`pending/entropia-app-desktop-changes`).
- L5: Entorno, textual: «Lo instalás vos por línea de comandos (recomendado)». Dispositivo, textual: «lo que consideres más práctico». Decisión: teléfono real por USB, porque la fase 0 mide batería, el ahorro de energía del fabricante y grabaciones largas, que un emulador no reproduce.
- L6: Estado del entorno al empezar: Java 17, Rust 1.95, Node 26 y pnpm 9.15 instalados; sin Android SDK, NDK, `adb` ni targets de Rust para Android.
