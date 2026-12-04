# Pruebas de extremo a extremo en Android (agent-device + Maestro)

Suite E2E que corre sobre la app compilada en un emulador Android, para detectar regresiones antes de dar por terminada cualquier implementación o corrección.
Rama: feat/local-neural-models. Herramientas: Maestro 2.13.0 y agent-device 0.21.36 del toolchain de Gentle Shell.

## Specs

- S1 «Quiero que integres las capacidades de agent-device y Maestro disponibles en Gentle Shell al flujo de desarrollo y validación de EntropIA Android.»
- S2 «Primero, auditá las funcionalidades existentes y diseñá una suite de pruebas automatizadas de extremo a extremo que cubra los principales flujos de uso, la persistencia de datos, los permisos, la navegación, la interfaz gráfica y el tratamiento de errores.»
- S3 «Priorizá la detección de regresiones.»
- S4 «Guardá las pruebas en el repositorio y documentá su ejecución.»
- S5 «En adelante, ninguna implementación o corrección deberá considerarse finalizada sin ejecutar las pruebas pertinentes sobre la aplicación compilada en el emulador Android.»

## Tasks

| ID | Tarea | Specs | Ruta | Estado | Commit |
|---|---|---|---|---|---|
| E1 | Emulador: instalar imagen API 35 x86_64, crear AVD, compilar APK x86_64 instalable | S1, S5 | inline | hecha | — |
| E2 | Auditoría de funcionalidades y plan de pruebas (flujos, persistencia, permisos, navegación, UI, errores) | S2, S3 | explore | hecha | — |
| E3 | Suite Maestro en el repo + script de ejecución (build → instalar → correr → reporte) | S1, S2, S3, S4 | worker | hecha | (este commit) |
| E4 | Correr la suite en el emulador, estabilizar y corregir fallas reales | S3, S5 | inline/worker | hecha | (este commit) |
| E5 | Documentación de ejecución y regla de cierre (AGENTS.md del proyecto) | S4, S5 | inline | hecha | (este commit) |

## Log

- L1 Pedido del usuario (textual): «Quiero que integres las capacidades de agent-device y Maestro disponibles en Gentle Shell al flujo de desarrollo y validación de EntropIA Android. Primero, auditá las funcionalidades existentes y diseñá una suite de pruebas automatizadas de extremo a extremo que cubra los principales flujos de uso, la persistencia de datos, los permisos, la navegación, la interfaz gráfica y el tratamiento de errores. Priorizá la detección de regresiones. Guardá las pruebas en el repositorio y documentá su ejecución. En adelante, ninguna implementación o corrección deberá considerarse finalizada sin ejecutar las pruebas pertinentes sobre la aplicación compilada en el emulador Android.»
- L2 Entorno: no había emulador ni AVD; agent-device no está en PATH (binario en ~/.local/share/gentle-shell-gpui/toolchain/devices/agent-device-0.21.36/node_modules/.bin/agent-device; `gentle-device` abre emuladores en el panel). Disco lleno (1,7 GB libres): se borraron target/debug de Rust (≈34 GB, caché regenerable). La app empaqueta solo arm64-v8a/armeabi-v7a; para el emulador x86_64 se compila un APK x86_64 aparte.
- L3 Auditoría (explore): rutas hash #/ (portada), #/lotes, #/lote/:id, #/documento/:id, #/foto/:id, #/entrevista/:id, #/exportar/:id, #/ajustes (router.ts:28-63). Sin data-testid: los selectores son textos en español de i18n.ts y aria-label. Captura por CameraX nativa (CameraXCaptureActivity), sin importación desde galería; en el emulador se usa la cámara virtual. Permisos en tiempo de ejecución: CAMERA, RECORD_AUDIO, POST_NOTIFICATIONS, ubicación (con diálogo propio «Sí»), BLUETOOTH_CONNECT. Errores deterministas: nombre de lote vacío («El nombre no puede estar vacío.»), título de ficha vacío («El título es obligatorio.»), exportar lote vacío («No hay contenido para exportar…»), acuse inválido («…8 caracteres hexadecimales.»), corchetes sin completar, permisos denegados («Permiso de cámara denegado», «Permiso de micrófono denegado»), aplanado sin modo Avanzada. Persistencia: SQLite app_data/entropia.db + app_data/files. Primera ejecución: corrección automática de documentos apagada, fórmula estándar precargada (sin guardar), GPS apagado, modo Clásica. Bloqueos: hoja de compartir y SAF salen del WebView (verificar el zip generado, no el selector); gestos del editor (arrastrar esquinas) se evitan usando botones.
- L4 Entorno listo: AVD EntropIA_E2E_API35 (system-images;android-35;google_apis;x86_64, pixel_7 1080×2400, 4 GB, cámara trasera virtualscene), abierto con `gentle-device open EntropIA_E2E_API35` → serial emulator-5554. APK x86_64 release 0.1.24 firmado con la clave de carga (`pnpm tauri android build --target x86_64 --apk`), instalado solo en el emulador. agent-device lee el árbol de accesibilidad del WebView («Ajustes», «Foto», «Grabar», «Lotes»). Maestro 2.13.0 pasó un flujo de humo (Lotes → «Nuevo lote»). Regla descubierta: no correr agent-device y Maestro a la vez (agent-device retiene UiAutomation → Maestro falla con gRPC UNAVAILABLE); cerrar la sesión de agent-device antes de Maestro.
- L5 Suite Maestro: 10 flujos en e2e/maestro/flows (01 primera ejecución, 02 lotes, 03 navegación, 04 documento, 05 foto, 06 entrevista con la regresión de la segunda grabación, 07 exportación, 08 permisos denegados, 09 ajustes persistentes, 10 acuses), subflujos en e2e/maestro/subflows, ejecutor scripts/e2e/android-e2e.sh (rechaza dispositivos que no sean emulator-*; arranca el emulador sin ventana). Corridas completas: 1 → 8/10, 2 → 9/10, 3 → 10/10, 5 → 10/10, 6 → 10/10 (~12,5 min); smoke 3/3. Todas las fallas fueron de las pruebas (tiempos, permisos que Maestro concede al abrir, eraseText que no borra textarea), no de la app.
- L6 Error de la app encontrado (no corregido): el aviso «Idioma actualizado.» nunca se ve, porque la app se vuelve a montar al cambiar de idioma ({#key langCur}) y se pierde el estado languageSaved (SettingsScreen switchLanguage). El cambio de idioma sí funciona.
- L7 Documentación: docs/testing/e2e-android.md. Regla de cierre en AGENTS.md del repo: ninguna implementación o corrección se da por terminada sin correr las pruebas pertinentes en el emulador (smoke como mínimo, el área tocada, la suite completa antes de cada versión).
