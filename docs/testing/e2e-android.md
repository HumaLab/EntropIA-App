# Pruebas de extremo a extremo en Android

Suite de regresión que maneja la **app compilada** en un **emulador Android**, como lo haría una persona: toca botones, saca fotos con la cámara virtual, graba audio, reinicia la app y comprueba lo que ve.

Herramientas: [Maestro](https://maestro.dev) (flujos YAML) y agent-device (para explorar la pantalla al escribir pruebas), ambos del toolchain de Gentle Shell.

## Regla de cierre

**Ninguna implementación o corrección se da por terminada sin correr las pruebas pertinentes sobre la app compilada en el emulador.**

| Qué cambió | Qué correr |
|---|---|
| Cualquier cambio | `--include-tags smoke` (3 flujos, ~4 min) |
| Un área concreta | los flujos de esa área (tabla de abajo) |
| Antes de cada versión para Play | la suite completa (~20 min) |

Si una prueba falla, se corrige la app (o la prueba, si estaba mal) y se vuelve a correr. Nunca se borra ni se debilita una prueba para que pase.

## Qué cubre

Cada flujo arranca con la app recién instalada (sin datos), salvo los pasos que reinician la app a propósito para probar la persistencia.

| Flujo | Área | Qué comprueba |
|---|---|---|
| `01_first_run` | ajustes, smoke | Valores de una instalación nueva: corrección automática de documentos y fotos apagada, GPS apagado, modo «Clásica», fórmula de consentimiento estándar precargada con el aviso de corchetes, enlace a la política de privacidad |
| `02_batches` | lotes, errores, smoke | Crear, nombre vacío («El nombre no puede estar vacío.»), renombrar, borrar lote vacío, no se puede borrar un lote con contenido, el lote sigue ahí tras reiniciar |
| `03_navigation` | navegación | Portada → Lotes → lote → atrás; volver desde Ajustes; botón Atrás de Android |
| `04_document_capture` | captura, errores | 2 páginas con la cámara; ficha con título vacío («El título es obligatorio.»); «Ficha guardada.»; el título persiste tras reiniciar |
| `05_photo_capture` | captura, smoke | Una foto con la cámara; aparece en el lote |
| `06_interview` | entrevista, permisos | Grabar, pausar, reanudar, detener; reproductor; consentimiento; **una segunda entrevista empieza vacía** (regresión de la 0.1.20) |
| `07_export` | exportación, errores | Lote vacío → «No hay contenido para exportar…»; lote con foto → tarjeta de resultado («Tamaño del paquete», «Compartir», «Guardar en carpeta») |
| `08_permissions_denied` | permisos, errores | Cámara y micrófono denegados → mensaje claro y la app sigue usable |
| `09_settings_persistence` | ajustes | Idioma inglés y vuelta a español, fórmula de consentimiento guardada y modo de procesamiento persisten tras reiniciar |
| `10_receipts` | exportación, errores | Código de acuse inválido → «El código tiene que tener 8 caracteres hexadecimales.» |
| `11_transcription` | entrevista | Grabar, guardar la ficha y tocar «Transcribir» sin modelos: avisa «Faltan modelos…» con el enlace «Gestionar modelos»; la ficha se guarda igual |
| `12_transcription_models` | entrevista | Instala los 4 modelos de transcripción desde archivo, transcribe, sale y vuelve a entrar durante el trabajo (reengancha al progreso si sigue corriendo), y repite con «Separar hablantes»; sin habla el resultado es «No se detectó habla en el audio.» |

## Cómo correrla

### 1. Una sola vez: crear el emulador

```sh
sdkmanager "emulator" "system-images;android-35;google_apis;x86_64"
echo no | avdmanager create avd -n EntropIA_E2E_API35 \
  -k "system-images;android-35;google_apis;x86_64" -d pixel_7
```

Conviene subir `hw.ramSize=4096` y poner `hw.camera.back=virtualscene` en `~/.android/avd/EntropIA_E2E_API35.avd/config.ini`.

### 2. Compilar el APK para el emulador

La app de Play solo trae código para teléfonos (ARM). El emulador es x86_64, así que hay un APK aparte:

```sh
scripts/e2e/android-e2e.sh --build          # compila e instala antes de correr
```

o, a mano: `cd apps/mobile && pnpm tauri android build --target x86_64 --apk`.

### 3. Correr

```sh
scripts/e2e/android-e2e.sh                          # suite completa
scripts/e2e/android-e2e.sh --include-tags smoke      # solo lo esencial
scripts/e2e/android-e2e.sh --include-tags interview  # un área
scripts/e2e/android-e2e.sh --skip-install            # sin reinstalar
```

El script arranca el emulador **sin ventana** si no está corriendo, instala el APK, corre los flujos en orden y deja en `e2e/.out/run-<fecha>/` (no se sube a git) las capturas, el informe JUnit y el registro del teléfono. Termina con error si falla algún flujo.

## Transcripción (flujos 11 y 12)

El flujo 11 corre siempre y no necesita nada especial. El flujo 12 instala
los cuatro modelos de transcripción (Moonshine tiny-es, Silero VAD,
segmentación pyannote y WeSpeaker) con el «Instalar desde archivo» de la
pantalla Modelos, usando la ruta real de instalación (verificación de
tamaño y sha256 incluida):

- Antes del flujo 12, el harness corre
  `scripts/e2e/stage-transcription-models.sh`, que verifica el sha256 de
  los 9 archivos en `/tmp/entropia-ml` contra el catálogo y los sube a
  `/sdcard/Download` con sus nombres exactos de catálogo.
- Si esas fuentes no están, el harness **salta el flujo 12 con un mensaje
  claro** y la suite sigue en verde (el flujo 11 ya cubre el camino sin
  modelos). No hace falta hacer nada a mano.
- El APK de la suite es release (no debuggable), así que no se puede
  plantar los modelos con `run-as`: el picker es el camino robusto y de
  paso prueba la instalación real.

Resultado determinista: el micrófono del emulador capta casi-silencio, así
que ambas transcripciones terminan con «No se detectó habla en el audio.»
— esa es la expectativa, no un fallo. Darle habla real no es viable en el
emulador sin ventana (sin inyección de micrófono; la paridad con habla
real la cubren los tests Kotlin contra el bench). El trabajo de silencio
tarda ~15–25 s fijos en el emulador y el recorrido salir→volver ~15 s, así
que al volver a entrar a veces sigue corriendo (el flujo lo comprueba con
un subflujo condicional) y a veces ya terminó: en ambos casos espera el
aviso final, lo que prueba que salir no cancela el trabajo.

Tiempos medidos en emulator-5554: flujo 11 ~1 min; flujo 12 ~6 min
(instalaciones con chequeo ORT de WeSpeaker incluidas; transcripción
simple ~23 s y con hablantes ~5 s de punta a punta en silencio).

## Cuidados

- **Nunca contra un teléfono real.** El script rechaza cualquier dispositivo que no sea `emulator-*`. El S22 de pruebas de campo tiene la versión de Play y datos reales.
- **agent-device y Maestro no pueden usar el emulador a la vez.** Cerrar la sesión de agent-device (`agent-device close`) antes de correr Maestro; el script lo hace solo.
- **No abrir el emulador con `gentle-device open`** para la suite: pone una ventana encima de la pantalla. El script lo arranca sin ventana.
- Sin red: la suite no descarga modelos. Lo neuronal (Avanzada, aplanado) se prueba aparte en un teléfono real.

## Escribir una prueba nueva

1. Arrancar la app en el emulador y mirar la pantalla: `agent-device --platform android --serial emulator-5554 open com.entropia.app` y `snapshot -i`. Los selectores son los textos en español de `apps/mobile/src/lib/i18n.ts` y las etiquetas `aria-label`.
2. Cerrar agent-device y escribir el flujo en `e2e/maestro/flows/NN_nombre.yaml`, con `tags` (`regression` y el área). Usar los subflujos de `e2e/maestro/subflows/` para arrancar limpio, crear un lote o reiniciar la app.
3. Agregarlo a `e2e/maestro/config.yaml` y a la tabla de arriba.
4. Correrlo hasta que pase **por la razón correcta**, y después la suite completa dos veces seguidas para descartar pruebas inestables.

Lecciones de la primera versión:
- Maestro concede los permisos al abrir la app: para probar una denegación hay que negarlos explícitamente.
- `eraseText` no borra el contenido de los `textarea` del WebView.
- Los avisos que desaparecen rápido no sirven como comprobación: es mejor comprobar el resultado que queda en pantalla.
- Con el teclado abierto (Gboard), no usar `scrollUntilVisible` sobre una tecla: el gesto barre el teclado, su árbol de accesibilidad se perturba y la tecla deja de matchear aunque se vea. Para sincronizar con el teclado, `extendedWaitUntil` sin gestos (ver flujo 04).
