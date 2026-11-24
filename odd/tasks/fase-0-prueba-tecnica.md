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
| T1 | Entorno Android: herramientas de línea de comandos en `~/Android/Sdk`, licencias aceptadas por el usuario, platform-tools, plataforma, build-tools, NDK, targets de Rust para Android y `scripts/android-env.sh` | S5 | inline + usuario (licencias) | hecha (SDK, NDK, licencias, targets y script verificados) | ver L11 |
| T2 | Esqueleto: workspace pnpm y app Tauri 2 + Svelte 5 en `apps/mobile`, que compila en escritorio | S1, S7, S8a | worker | hecha (build, svelte-check, cargo check y clippy pasan; revisión nativa aprobada) | fc80833, 501ea13 |
| T3 | Android: `tauri android init`, build e instalación en el teléfono por USB | S1, S6, S8a | worker + usuario (teléfono) | hecha: la app corre en el S22 (captura verificada) | 6ac133e |
| T4 | Grabación larga en un servicio en primer plano, AAC-LC; medir batería y tamaño | S4, S8b | worker (implementación) + usuario (prueba de 2 h) | hecha: 2:00:09 sin cortes, 9 % de batería | 8a9a31f, ea2ae56, b52c76c |
| T5 | Corte y recuperación: truncado en la última trama, reanudación, pérdida máxima y verificación en Lite y Pro | S8c | worker + usuario | hecha: recuperación, unión y Lite/Pro verificados | 8046bd8, 0da07cb |
| T6 | Comparación de cámaras con los criterios de S8d | S3, S8d | worker + usuario | hecha: medición de las tres cámaras | ad2ca76, b119061 |
| T7 | Zip64 de más de 4 GiB con sha256, memoria plana | S2, S8e | worker + usuario | hecha: Zip64 4,8 GB, sha256 OK, 29 MB de heap | 88aacde, b1d7026 |
| T8 | Compartir y guardar el zip; espacio extra | S2, S8f | worker + usuario | hecha: hoja de compartir y guardado en Descargas | b1d7026, d1a68e0 |
| T9 | Backup automático excluido, probado con `adb shell bmgr` | S8g | inline | hecha: «Backup is not allowed» | ver L19 |
| T10 | Nota de resultados con medidas y decisiones para la fase 1 | S8h | inline | hecha: docs/fase-0-resultados.md | ver L27 |

## Log

- L1 (pedido original, textual): «quiero que armes un plan para desarrollar una app para captura de fotos y audio (entrevistas) en /home/agustin/OpenCode/EntropIA-App/ como aprte del Stack de EntropIA, la idea es que los usuarios de entropIA peudan hacer el proceso de digitalizacion de iamgenes y audio dentro del stack desde la app y luego pasarlo a EntropIA Lite o Pro Repo de la app: /home/agustin/OpenCode/EntropIA-App/ ¿se entiende??»
- L2: Decisiones del plan, textuales: «Android primero, iOS después (recomendado)»; «Paquete de archivo (recomendado)»; «Captura + edición básica (recomendado)»; «Consentimiento oral al inicio del audio».
- L3: El plan pasó tres Judgment Day; cada ronda se resolvió en `PLAN.md`. Registro: Engram #4605.
- L4 (textual): «anotá los cambios sugeridos para entropia lite y pro en engram y pasemos a la app movil». Los cambios para Lite/Pro quedaron en Engram #4606 (`pending/entropia-app-desktop-changes`).
- L5: Entorno, textual: «Lo instalás vos por línea de comandos (recomendado)». Dispositivo, textual: «lo que consideres más práctico». Decisión: teléfono real por USB, porque la fase 0 mide batería, el ahorro de energía del fabricante y grabaciones largas, que un emulador no reproduce.
- L6: Estado del entorno al empezar: Java 17, Rust 1.95, Node 26 y pnpm 9.15 instalados; sin Android SDK, NDK, `adb` ni targets de Rust para Android.
- L7: T1 en curso. Instaladas las herramientas de línea de comandos 23.0 en `~/Android/Sdk/cmdline-tools/latest` (sha1 verificado contra `repository2-3.xml`) y los targets de Rust `aarch64`, `armv7`, `i686` y `x86_64` para Android. `sdkmanager` quedó obsoleto: lo reemplaza `android sdk`. Paquetes elegidos: `platform-tools`, `platforms/android-36`, `build-tools` (última) y `ndk/29.0.14206865` (estable).
- L8: La revisión nativa del primer commit del esqueleto (f08ed37) se cortó con `lens_context_budget_exceeded`: 5775 líneas, de las que 5477 eran lockfiles. No se creó autoridad de revisión.
- L9 (textual): «Partir el commit y revisar solo el código». Se rehizo el commit local en dos: fc80833 (lockfiles; assess: no requiere revisión, bajo presupuesto) y 501ea13 (código; revisión nativa con la lente de riesgo aprobada y reconocida, linaje `review-9234e66bf11627d8`).
- L10: Tramo de commits: 37693e4 (plan y tareas), fc80833 y 501ea13. Pasa las ~400 líneas por el plan (documento) y el esqueleto.
- L11 (textual): «ya Instalar los paquetes del SDK y aceptar las licencias». Verificado: `platform-tools` (adb 37.0.3), `platforms/android-36`, `ndk/29.0.14206865` y la licencia `android-sdk-license`. Faltaba `build-tools` (el paquete sin versión no se instaló): se instaló `build-tools/36.1.0` bajo la licencia ya aceptada. `scripts/android-env.sh` define `ANDROID_HOME`, `NDK_HOME`, `JAVA_HOME` (JDK 17) y el `PATH`; probado con valores por defecto y con `ANDROID_HOME` propio. Commit 7e3bad6.
- L12: T3, primera parte (commit 6ac133e). `tauri android init --ci` generó `src-tauri/gen/android`: AGP 9.3.1, Gradle 9.6.1, minSdk 24 y applicationId `com.entropia.app`. Tauri generó compileSdk y targetSdk 37; se bajaron a 36, la plataforma instalada. APK de depuración para `arm64-v8a`: 116 MB (con símbolos de depuración), en 2 min 14 s. Gradle bajó por su cuenta `build-tools/36.0.0`, bajo la licencia ya aceptada. Los chequeos de escritorio siguen pasando. Revisión nativa aprobada (linaje `review-9a3f1e17411549e3`), con un hallazgo informativo refutado: el backup en la nube de Android sigue activo por defecto. Queda para T9 y para cuando la app guarde capturas (T4), como pide el plan (`android:allowBackup="false"`).
- L13 (textual): «tengo un samsung S22 lo conecto a esta pop os via usb???», «ya conecté el s22», «ya lo desbloqué peor no se como hago para que no se vuelva a bloquear??». Teléfono: Samsung Galaxy S22 (SM-S901E), Android 16 (SDK 36), One UI 8.0, `arm64-v8a`, 21 GB libres de 104 GB. `adb` lo vio autorizado sin reglas udev extra. La APK se instaló en 6 s y la app abrió en primer plano (`com.entropia.app/.MainActivity`), mostrando «EntropIA App», «Prueba técnica (fase 0)» y «Versión 0.1.0». En el log solo hubo ruido del sistema (`ashmem` y `libpenguin.so` de Samsung). Para que no se bloquee mientras está enchufado: `adb shell svc power stayon usb`. Hay que revertirlo con `adb shell svc power stayon false` antes de la prueba de 2 horas con la pantalla apagada (T4).
- L14: T4, implementación. La primera corrida del worker se colgó 30 min en un comando, probablemente un prompt interactivo sin terminal, y no dejó cambios. Se relanzó con comandos no interactivos (`CI=true`, `</dev/null`, `timeout`). Commits 431d232 (permisos generados y lockfiles) y 8a9a31f (plugin `tauri-plugin-capture` con `RecordingService`, backup desactivado, sección «Grabación» y `scripts/adts-info.py`).
- L15 (textual): «Sí, grabá 20 segundos». Prueba en vivo en el S22. **Defecto:** al tocar «Grabar», la interfaz mostró «No se pudo iniciar la grabación» y «Estado: Detenida · 00:00:00», pero el servicio grababa: `isForeground=true`, tipo micrófono, notificación `capture_recording` e indicador de micrófono, y el archivo crecía de 330.960 a 623.909 bytes. «Detener» quedó deshabilitado, así que no se podía parar desde la app. Se detuvo con `adb shell am force-stop com.entropia.app`. El archivo cortado así se leyó entero: 2636 tramas, LC, 48 kHz, mono, 56.235 ms y 0 bytes sobrantes (primer dato para T5). Bitrate medido: unos 130 kbps con las cabeceras ADTS. Los archivos de prueba se borraron del teléfono y de la PC. Detalle visual: el título queda debajo de la barra de estado, porque falta el margen seguro.
- L16: Corrección del defecto de L15.
  - Un worker de corrección falló sin informe y dejó una grabación huérfana: empezó a las 20:14:46 y duró cerca de 1 min. Se detuvo con `force-stop` y se borró.
  - Diagnóstico de solo lectura (explore): el comando de inicio corre en el hilo principal y rechazaba la promesa a los 3 s, aunque el servicio llegaba a grabar más tarde. Además, la interfaz solo refrescaba el estado tras un éxito.
  - Commit ea2ae56: inicio optimista, sin bloquear; foreground antes de preparar el `MediaRecorder`; estado `error` en Rust y en la interfaz; `stop` sin servicio llama a `stopService`; `onDestroy` conserva el archivo; margen seguro en pantalla.
  - Prueba del worker en el teléfono: 15 s, «Grabando · 00:00:15», «Detener» funcionó, 735 tramas, LC, 48 kHz, mono, 15.680 ms y 0 bytes sobrantes. Archivo borrado.
- L17: Verificación independiente (riesgo ítem 2):
  - pasan S8b, permisos, `adts-info` y los tests; quedan parciales los caminos sin forma de detener la grabación, el estado en la interfaz y el backup;
  - defectos encontrados: D1 (el sondeo se cortaba tras 10 s de inicio lento), D2 («Iniciando…» quedaba trabado tras un rechazo), D3 («Grabar» deshabilitado en `error`), D4 (dominios `device_*` sin excluir), D6 (sin `OnErrorListener`), D7 (`stopSelf` sin `startForeground`);
  - D5 (la notificación no es obligatoria) y D8 (doble toque) quedan como avisos.
  - Commits 408d247 (lock de Vitest) y b52c76c: lógica de la interfaz en `src/lib/recording-ui.ts` con 11 tests de Vitest (RED → GREEN), D1-D4, D6 y D7 corregidos, y `.atl/` (registro local de skills) ignorado.
- L18: La revisión nativa del rango 431d232..ea2ae56 (linaje `review-1b3ce0a687928abb`, lentes riesgo, resiliencia y confiabilidad, escalada ítem 2) quedó bloqueada: el proveedor `xai` del revisor de resiliencia no tiene credenciales (`invalid_grant`). Lo resuelve el usuario.
- L19 (textual): «listo, dejemo la revision esta ves la saltamos, avancemos». Al reintentar con otro modelo, la revisión corrió sobre la versión vieja y pidió correcciones. Para revisar el código actual había que recuperarla, y eso quedó trabado en una cadena: `gentle-ai review recover` pide `gentle-ai sync`, y este pide `@opencode/plugin` 2.0.4 en `~/.config/opencode`. Decisión del usuario: este candidato queda sin revisión nativa. Mientras esté pendiente, el freno de entrega bloquea push y PR de la rama. T9 verificada en el S22: `adb shell bmgr backupnow com.entropia.app` → «Package com.entropia.app with result: Backup is not allowed».
- L20 (textual): «mientras grabo las 2 horas resolve lo de la revision, hace vos». Se instaló `@opencode/plugin` 2.0.4 en `~/.config/opencode`: dio `ERESOLVE` y se repitió con `--force`, como indicaba el error; `@opentui` y `solid-js` siguen instalados; respaldo en `/tmp/opencode-package.json.bak`. Después corrieron `gentle-ai sync` y `gentle-ai review recover` con la disposición `scope_changed` (sucesor `review-062c5f2474a6fb1c`). La revisión del código actual (431d232..HEAD, lentes riesgo, resiliencia y confiabilidad) quedó aprobada y cerrada. Dejó 6 hallazgos informativos para después: R3-start-latch, R3-stop-failure-as-success, R3-service-paths-untested, R3-error-poll-forever, R3-stale-file-list-after-notification-stop y R3-desktop-startup-alert.
- L21: Prueba de 2 horas (T4) en el S22, desenchufado, pantalla apagada y batería en modo por defecto. Grabación desde las 21:41:30 hasta las 23:41. Archivo de 117.708.846 bytes con 337.920 tramas, LC, 48 kHz, mono, `duration_ms` 7.208.960 (2:00:09) y 0 bytes sobrantes; coincide con el tiempo de reloj, sin cortes. Unos 58,8 MB por hora (~131 kbps con las cabeceras ADTS). Al terminar no quedaba el servicio corriendo. Batería al final: 91 % (el usuario). El historial muestra 93 % a las 23:14 y 91 % a las 23:39; falta el porcentaje inicial para calcular el consumo. El archivo se borró del teléfono y de la PC.
- L22 (textual): «100%». Batería al empezar: 100 %; al terminar: 91 %. Consumo: 9 % en 2 horas, unos 4,5 % por hora. T4 cerrada.
- L23 (textual): «HECHO». Prueba de T5 en el S22. Quedaron dos grabaciones:
  - 20261124-000454: terminada normal, 883 tramas, 18.837 ms, sin marca de corte. Probablemente el primer intento: deslizar la app desde recientes no mata un servicio en primer plano, así que la grabación siguió y se detuvo a mano.
  - 20261124-000611: interrumpida y continuada, con la marca «corte» en 20.459 ms. Archivo unido de 1402 tramas, LC, 48 kHz y mono: `adts-info` da 29.909 ms y el sidecar 29.910 ms (1 ms de redondeo, dentro de la tolerancia de una trama), con 0 bytes sobrantes y 0 descartados.
  - Pendiente de S8c: reproducir el archivo unido en Lite y en Pro y comparar `duration_ms`. Los archivos se borraron del teléfono y de la PC.
- L24 (textual): «REPETIMOS», «hecho, lo hice deslizando», «confirmado, está igual 49s». Segunda prueba de T5: deslizar desde recientes esta vez sí cerró la app; según el caso, Samsung cierra o no el proceso, y la recuperación funciona en los dos. Archivo unido con la marca «corte» en 38.741 ms: 2341 tramas, LC, 48 kHz, mono, 49.941 ms según `adts-info` y según el sidecar, 0 bytes sobrantes, 0 descartados. El usuario lo importó en Lite y en Pro: los dos lo reproducen entero y muestran 49 s. S8c cumplido; T5 cerrada. El archivo se borró del teléfono; la copia en `~/entropia-prueba-t5/` la borra el usuario.
- L25 (textual): «funciono todo en modo avion». T6, medición en el S22 de una foto por método, tomada en modo avión desde el primer uso:
  - CameraX dentro de la app: JPEG, 4080×3060 (12,5 MP), 8,71 MB, EXIF sin GPS.
  - Cámara del sistema: JPEG, 4000×3000 (12,0 MP), 2,80 MB, EXIF sin GPS.
  - Escáner de ML Kit: JPEG procesado (recortado y enderezado), 2165×3084 (6,7 MP), 1,35 MB, sin EXIF. No entrega el original.
  - Los tres funcionaron sin red y ninguno guardó en HEIC. Las fotos se borraron del teléfono y de la PC.
  - Conclusión para la fase 1: CameraX como cámara principal, porque entrega el original a resolución completa, en JPEG y sin ubicación. El escáner de ML Kit sirve como ayuda para documentos, pero no reemplaza al original. Tope por defecto: la resolución máxima del sensor (12,5 MP en el S22), muy por debajo de los 100 MP del contrato. Pendiente: bajar el peso de CameraX (calidad JPEG ~90) en la fase 3.
- L26: T7 y T8 en el S22.
  - Datos de prueba: 9 archivos de 512 MiB de bytes pseudoaleatorios.
  - «Guardar en carpeta» fallaba con «No hay selector de archivos disponible»: el chequeo `resolveActivity()` previo da null en Android 11+ por la visibilidad de paquetes. Se quitó el chequeo y se atrapa `ActivityNotFoundException` (commit d1a68e0).
  - Zip: 4.831.840.271 bytes en modo STORED con Zip64, 9 entradas más `manifest-sha256.txt`. Lo guardado en Descargas pesó lo mismo: 4,5 GB en 31 s.
  - Copia a la PC por USB: 116 s (39,5 MB/s). `verify-zip.py`: «Zip64: sí (requerido)», 9 de 9 sha256 verificados, OK.
  - Segunda corrida de «Armar zip» (textual de la pantalla): «Zip listo: 9 entradas, 4.5 GB en 40 s. Pico de heap: 29.0 MB. Espacio libre: 7.0 GB → 6.9 GB». La memoria quedó plana (29 MB para 4,5 GB). El espacio casi no varió porque esa corrida sobrescribió el zip anterior.
  - Espacio extra de exportar: un zip del tamaño del lote en la caché de la app, más la copia en la carpeta de destino. En total, unas 2 veces el lote además de los originales.
  - La hoja de compartir abrió; no se compartió a ningún destino. La copia de la PC se borró. Quedan por borrar los datos de la app («Borrar datos de prueba») y `Download/zip-test.zip`, que borra el usuario.
- L27 (textual): «si, hacelo». T10: nota de resultados en `docs/fase-0-resultados.md`, con las decisiones para la fase 1, las medidas de T4 a T8, los defectos corregidos y los pendientes. Fase 0 completa.
