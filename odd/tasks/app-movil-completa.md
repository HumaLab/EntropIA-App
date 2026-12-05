# App móvil completa (Android): pendientes de la fase 3 y etapas A-C de la auditoría

Termina la app Android antes de empezar la fase 2 (importador en Lite/Pro). No cambia el contrato `spec/package-v1.md`: cada paquete se sigue validando con `spec/tools/validate-package.py`.
Fuentes: `odd/tasks/fase-3-app.md`, `docs/research/2026-11-auditoria-reutilizacion.md` («Plan por etapas», A-C) y `PLAN.md`. Rama `feat/app-movil-completa`, local, sin push.

## Specs

- S1 (textual): «vamos con el 1 y 2», sobre esta propuesta: «1. Lo que quedó pendiente de la fase 3: que el GPS escriba la ubicación en las fotos cuando está prendido; la prueba con poco espacio libre. 2. Las etapas A a C de la auditoría: sacar ML Kit, agregar los avisos de licencias de terceros y los primeros tests de Kotlin; en la grabación: control del espacio libre, manejo de llamadas y del foco de audio, y micrófono externo; en los documentos: filtros para la versión editada, estimación de la proporción de la hoja y sugerencia automática de esquinas.»
- S2 GPS en las fotos (`PLAN.md` «Ficha de datos», «En el teléfono»): «La ubicación GPS viene **apagada**. Con el GPS apagado, la app no escribe la ubicación en las fotos, y quita los datos de ubicación de cualquier imagen que la traiga. Los píxeles del original no se tocan.» Decisión del usuario: con el GPS prendido se guarda la ubicación «Precisa». Test de `PLAN.md`: «los JPEG del paquete no traen ubicación con el GPS apagado, y la traen con el GPS prendido.»
- S3 Poco espacio libre: «Prueba con poco espacio libre, que no hicimos» (exportación, `PLAN.md` fase 3: «poco espacio libre al exportar»).
- S4 Higiene (auditoría, etapa A):
  - S4a «Sacar ML Kit y el comando `capture_mlkit_scanner` de la fase 0 del plugin; regenerar los permisos.»
  - S4b «Agregar `THIRD_PARTY_NOTICES.md` y la regla de no copiar código sin licencia.»
  - S4c «Tests JVM de Kotlin: `AdtsRecovery.scanBytes` (con los casos de `scripts/adts-info.py`) y `EditMath`.»
- S5 Grabación (etapa B):
  - S5a «Control de espacio libre durante la grabación: detener y avisar con un margen.»
  - S5b «Foco de audio y llamadas: marcador de interrupción y pausa.» Decisión del usuario: «Pausa sola y marca «interrupción»»; al terminar la llamada la app avisa y el usuario toca Reanudar.
  - S5c «Selección de micrófono externo, USB o Bluetooth, con prueba en el dispositivo.»
- S6 Documentos (etapa C):
  - S6a «Copiar el raster de MakeACopy y ofrecer los filtros «original / realzado / blanco y negro» **solo en la versión editada**.»
  - S6b «Estimar la proporción en la corrección de perspectiva.»
  - S6c «Sugerencia de esquinas»: «Integrar al ganador como sugerencia que el usuario confirma»; nunca recorta solo.

## Tasks

| ID | Qué | Specs | Ruta | Estado | Commit |
|---|---|---|---|---|---|
| T1 | Sacar ML Kit y los comandos de prueba de la fase 0 que ya no se usan; regenerar permisos | S4a | worker | hecha y verificada; revisión nativa pendiente (pide consentimiento) | ab61571 |
| T2 | `THIRD_PARTY_NOTICES.md` y regla de licencias | S4b | inline | hecha | c0f175e |
| T3 | Arnés de tests JVM del plugin: `AdtsRecovery`, `EditMath` | S4c | worker | hecha: 23 tests JVM | 9b3dfe6 |
| T4 | GPS precisa en fotos y páginas con el interruptor prendido; sin ubicación con el apagado | S2 | worker | hecha y verificada (falta probar en el S22) | 2112429 |
| T5 | Espacio libre durante la grabación (detener y avisar con margen) | S5a | worker | hecha y verificada (falta probar en el S22) | f87cae7 |
| T6 | Foco de audio y llamadas: pausa automática con marcador «interrupción» | S5b | worker | hecha y verificada (falta probar en el S22) | bdbdaf6 |
| T7 | Micrófono externo USB o Bluetooth | S5c | worker | hecha y verificada (falta probar en el S22) | 962bd39 |
| T8 | Filtros de la versión editada (raster de MakeACopy, Apache-2.0) | S6a | worker | hecha y verificada (falta probar en el S22) | 841d5af |
| T9 | Estimación de la proporción en la perspectiva | S6b | worker | hecha: implementada desde el paper de Zhang y He, sin copiar código; todavía no se usa desde la interfaz (no hay editor de 4 esquinas) | 2193f80 |
| T10 | Editor de 4 esquinas (perspectiva) y sugerencia automática que el usuario confirma | S6c | worker | hecha (falta probar en el S22 con documentos reales) | 5a10dbc |
| T12 | Adopción de una grabación cortada por espacio: usar la duración medida, nunca 1 ms (aviso T5 R3-4) | S5a | worker | hecha | b6f5cac |
| T13 | Reanudar tras un corte durante la espera de Bluetooth: no puede informar éxito sin grabar (aviso T7 R3-2) | S5c | worker | hecha | 26ce0c8 |
| T14 | Carrera residual de T13 (aviso L20 R3-002): reservar el arranque en un solo paso sincronizado (`StartReservation`), tomado por el plugin en lugar de las dos lecturas sueltas y liberado por el servicio después de `start()` | S5c | worker | hecha | ver git log |
| T11 | Prueba en el S22: GPS, poco espacio al exportar y al grabar, llamada, micrófono externo, filtros, esquinas | S3, S2, S5, S6 | usuario | pendiente | — |

## Prueba en el S22 (T11)

1. GPS: en Ajustes, prender el GPS y elegir «Precisa» en el permiso; sacar una foto y una página afuera, y comprobar con `exiftool` que tienen latitud y longitud. Apagar el GPS: sin ubicación. Elegir «Aproximada»: el GPS queda apagado, con aviso.
2. Primera captura de un documento nuevo con el GPS prendido: trae ubicación.
3. Poco espacio al exportar: llenar el teléfono hasta que quede menos de 2× el lote; Exportar avisa y no empieza.
4. Poco espacio al grabar: con menos de 200 MB libres, la grabación no arranca. Con unos 60 MB, se detiene sola, avisa, y el archivo se reproduce.
5. Llamada durante una entrevista: atenderla pausa la grabación y deja un marcador «interrupción»; mientras dura la llamada no se puede reanudar; al cortar, avisa y se reanuda tocando el botón. Rechazarla o perderla no pausa.
6. Música o un mensaje de voz de otra app: la grabación no se pausa.
7. Micrófono USB o con cable: aparece el selector y se graba con él; al desconectarlo, avisa y sigue con el del teléfono.
8. Micrófono Bluetooth: pide el permiso una sola vez; graba desde el auricular desde el primer segundo; si se niega el permiso o falla la conexión, graba con el del teléfono y avisa.
9. Filtros: «Realzado» y «Blanco y negro» en una página sin otro cambio, apaisada y vertical. El original queda igual.
10. Perspectiva: en una página de documento, el modo Perspectiva sugiere esquinas; corregirlas, aplicar, y comprobar que la hoja queda derecha y con su proporción.
11. Exportar un lote con todo lo anterior y validarlo con `spec/tools/validate-package.py`.

## Log

- L1 (pedido original, textual): «mi idea es desarrollar complata la app movil y depsues de que esté completamente desarrollada arrancar con fase 2 de lite y pro, pro ahora solo app movil, te parece??» y luego «vamos con el 1 y 2».
- L2 Decisiones del usuario: llamadas → «Pausa sola y marca «interrupción» (Recomendado)»; GPS → «Precisa (Recomendado)». Fase 4 y fase 2 quedan para después. `adb` no está instalado en esta máquina: las pruebas en el S22 las hace el usuario.
- L3 T1: el verificador independiente dio PASS. La revisión nativa quedó «due» (ítem 5) y espera el consentimiento del usuario.
- L4 T4: el verificador dio FAIL (primera captura sin GPS en `App.svelte`; permiso aceptado ante cualquier error; fix aproximado aceptado; escucha en segundo plano). Corregido y comprobado: 159 tests de vitest y 36 JVM.
- L5 T5: el verificador dio FAIL (un motivo de corte que se quedaba pegado rompía la grabación siguiente; un archivo no registrado si la interfaz no estaba abierta). Corregido; 172 tests.
- L6 T6: el verificador dio FAIL (la pérdida de foco quedaba trabada; reanudar durante la llamada duplicaba marcadores; el callback de silencio podía tomar la configuración de otra app; marcadores no durables ni sobre la línea unida). Corregido y vuelto a verificar: PASS. Decisión del parent, a revisar por el usuario: **sonar no pausa**; solo pausa cuando la llamada toma el micrófono, así una llamada rechazada o perdida no deja marcador. Los marcadores que exceden el final por hasta 1500 ms se ajustan a `duration_ms`. Pendiente en el dispositivo: si el sistema pide el foco mientras suena (F2).
- L7 T7: el verificador dio FAIL (al negar el permiso de Bluetooth se volvía a pedir sin fin; se grababa sin esperar la conexión SCO). Corregido y vuelto a verificar: PASS, con tres carreras chicas también corregidas. 68 tests JVM y 202 de vitest.
- L8 T8: el raster de MakeACopy (Apache-2.0) viene de Sheet (GPL-3.0), del mismo único autor, que lo cede por escrito bajo Apache-2.0 (README de MakeACopy). Se sumó la excepción a la regla 3 y una pantalla de licencias en Ajustes. La migración SQLite pasa a la v2 (columna `files.filter`); `schema_version` del paquete sigue en 1. El verificador dio FAIL (filtro sobre un bitmap inmutable); corregido. Los filtros reducen la versión editada a 24 MP como máximo.
- L9 T9: `EditMath.estimateAspect` con su espejo en TS y 7 casos en cada lado. Hallazgo: `PageEditor` solo recorta por rectángulo; `applyQuad` existe pero ninguna pantalla lo usa. T10 suma el editor de 4 esquinas.
- L10 T10, decisión del parent: la sugerencia de esquinas se hace en Kotlin puro (bordes y Hough sobre una copia reducida), sin OpenCV ni ONNX Runtime. Así no crece el APK ni hay modelos con licencias que revisar. Si la precisión con documentos reales no alcanza, se compara después con DocQuad (MakeACopy).
- L11 T10: modo «Rectángulo / Perspectiva» en el editor, con cuatro esquinas que se arrastran, lupa, y Aplicar desactivado si el cuadrilátero no es válido. `suggest_corners` en Kotlin puro (Sobel, Otsu y Hough sobre ~640 px) acierta dentro del 2 % en los casos sintéticos. Nunca se aplica solo. El parent limitó la sugerencia a las páginas de documento: en las fotos, el modo perspectiva arranca desde un margen, sin sugerencia. 237 tests de vitest y 100 JVM.
- L12 Revisión nativa: T1 (`ab61571`) aprobada; hubo un hallazgo informativo, ya cubierto por el verificador. T4 (`2112429`) pidió corregir R1-GPS-BACKEND-BYPASS (CRITICAL): el backend nativo confiaba en el `gpsEnabled` de la interfaz. Corrección: un flag nativo en SharedPreferences, que solo se prende con un diálogo nativo de confirmación; cada captura usa `effectiveGps`, que exige el pedido, el flag y el permiso FINE. Aprobada en el worktree (`b9dac90`) y pasada a la rama como `cccbfc9`. Avisos no bloqueantes de T4: R3-001 a R3-005 (estado de ubicación sin releer el EXIF, GPS en escritorio, aviso de primera captura fuera de contexto, helpers de formato duplicados, sin test del round-trip EXIF).
- L13 Revisión nativa de T5 (`f87cae7`): aprobada sin correcciones. Avisos no bloqueantes para después: R3-1 (cableado del registro tras el corte por espacio, sin test), R3-2 (el truncado corre en el hilo principal), R3-3 (`findAdoptableFinished` adopta cualquier estado que no sea `interrupted`), **R3-4 (al adoptar, si falta `durationMs` registra 1 ms: hay que usar la duración medida)**, R3-5 (el token `low_space` como etiqueta de marcador).
- L14 Revisión nativa de T6 (`bdbdaf6`): aprobada sin correcciones. Avisos no bloqueantes: R3-1 (la cadena de marcas durables en el sidecar no tiene test automático), R3-2 (la sincronización posterior al stop busca por el nombre del segmento, que tras «Continuar» puede no coincidir), R3-3 (la ventana de ±1500 ms también absorbe una segunda interrupción real muy cercana).
- L15 Revisión nativa de T7 (`962bd39`): aprobada. R4-bt-pending-path-divergence (BLOCKER) quedó refutado. Avisos no bloqueantes para después: R1-BT-RECEIVER-SPOOF (el broadcast SCO de Android <12 no restringe el emisor), **R3-2 (reanudar tras un corte durante la espera de Bluetooth da éxito sin grabar)**, R3-1 (con Bluetooth propio se enmascara el modo de una llamada VoIP), R3-3 (sin tests del ciclo concurrente), R3-4 (la lista de micrófonos no se refresca), R4 (la lista de Bluetooth se oculta sin permiso; cancelar no corta la espera).
- L16 Revisión nativa de T8 (`841d5af`): pidió corregir R3-001 (BLOCKER): un `filter` nulo llegaría a Android como la cadena `"null"`. Comprobado que no se reproduce: `JSObject.getString(key, default)` de Tauri revisa `isNull` y devuelve el valor por defecto. Igual se aplicó una corrección defensiva: `mobile.rs` no manda la clave cuando no hay filtro. Aprobada (`6dee5f8` en el worktree, `032d1d7` en la rama). Aviso: R3-002 (fijar el manifiesto exportado con una prueba de igualdad exacta).
- L17 El usuario aprobó corregir los avisos T5 R3-4 y T7 R3-2 («si»). Se agregan como T12 y T13.
- L18 T12: `listRecordings` mide la duración ADTS si el sidecar no la trae; la adopción exige `finished` y una duración medida ≥1. `recoverStoppedFile` tampoco inventa duraciones: sin una medida, deja el archivo para la recuperación. 248 tests de vitest.
- L19 T13: `ScoWait.canBeginResume` rechaza reanudar mientras dura la espera del Bluetooth, antes de crear el segmento, con «Se está conectando el micrófono; esperá unos segundos y probá de nuevo». Si la carrera llega igual al servicio, borra solo el segmento nuevo y vacío, nunca el original. 249 tests de vitest y 108 JVM.
- L20 Revisión nativa de T12+T13 (`b6f5cac`..`26ce0c8`): aprobada. Avisos no bloqueantes: R3-001 (el escaneo de duración corre en cada listado y puede repetirse para un archivo sin tramas), R3-002 (una carrera entre la guardia y el servicio todavía puede informar éxito, ahora en una ventana mucho menor), R3-003 (`resolveRecoveredStopFile` no exige `finished`; ya era así antes), R3-004 (sin test del cableado nativo), R3-005 (en esa candidata, la fila de T13 seguía figurando pendiente; ya está corregida). APK con T12 y T13 instalado en el S22.
- L21 El usuario: «si», para cerrar la carrera residual R3-002 de L20. Causa (exploración): el plugin controla con `isStarting()` y `status()` por separado y resuelve éxito apenas encola el intent; otro arranque o reanudación con micrófono Bluetooth en el medio arma la espera, el servicio descarta la reanudación y la pantalla ya recibió éxito. Arreglo: `StartReservation` (tomar y controlar en un paso; un segundo arranque recibe «Ya hay una grabación activa»), liberada en `onStartCommand` cuando termina la rama `ACTION_START`, después de que `start()` fijó el estado. Test RED: `StartReservationTest`.
- L22 T14 hecha. Verificación independiente (riesgo ítem 4): PASS en S5c; su aviso (el plugin leía el estado antes de tomar el lock y podía reservar con un dato viejo) se corrigió: `tryReserve` recibe una función y lee el estado adentro del lock, solo cuando no hay reserva tomada. Kotlin: 596 tests, 0 fallos (StartReservationTest 5/5). E2E en el emulador (`--build --include-tags smoke,interview`): 4 pasaron, 0 fallaron (e2e/.out/run-20261205-040139). Avisos que quedan: sin red de seguridad si Android acepta el intent y nunca llama a `onStartCommand` con el proceso vivo (muy improbable; bloquearía grabar hasta reiniciar la app); un arranque durante el cierre de otra grabación («Se está cerrando la grabación…») sigue respondiendo éxito antes de que el servicio lo rechace (ya era así); sin test del cableado nativo (R3-004).
- L23 Segunda verificación independiente (riesgo ítem 4) sobre 112447e: PASS en S5c; aviso bajo: el plugin leía `status()` e `isStarting()` por separado y, si la espera del Bluetooth terminaba entre las dos lecturas, veía `idle` y `false` mientras ya grababa (ventana que ya existía antes). Corregido con `RecordingController.startSnapshot()` (las dos lecturas juntas bajo el monitor del grabador) y un test de que no se lee el estado con una reserva tomada. Kotlin desde cero: 597 tests, 0 fallos (StartReservationTest 6/6). E2E en el emulador (`--build --include-tags smoke,interview`): 4 pasaron, 0 fallaron (e2e/.out/run-20261205-111439).
- L24 Verificación independiente (riesgo ítem 4) de bde9252: PASS en S5c. Todo escritor de `state` y `btStarting` corre bajo el monitor del grabador; el orden de locks es siempre reserva → monitor, sin el inverso; sin cambios fuera de lo descripto. Kotlin desde cero: 597 tests, 0 fallos (StartReservationTest 6/6). Revisión nativa de bde9252 (review-4660d0f775807117): aprobada sin hallazgos.
