# Inventario de la app Android actual — auditoría UI/UX (T1/A1, S2)

Fuente de verdad de lo que el rediseño debe cubrir ("no se puede perder ninguna función").
Lectura directa del código; cada punto cita archivo:línea.

Estado: completo (pantallas, acciones, estados, ajustes, permisos, nativo,
iconografía, tokens). Capturas en `capturas/` (ver `capturas.md`).

---

## Rutas (`apps/mobile/src/lib/router.ts:11-32`)

8 rutas por hash (`parseHash`/`hashFor`, `:34-101`): `#/` portada · `#/lotes` ·
`#/lote/:id` · `#/documento/:id` · `#/foto/:id` · `#/entrevista/:id` ·
`#/exportar/:id` · `#/ajustes`. Hash desconocido → portada. Ajustes recuerda
retorno (portada o lotes, `App.svelte:710-727`); ítem movido navega al lote
nuevo (`router.ts:55-72`, `MoveItemSheet`/`DocumentScreen`). Todo el texto UI
sale de `lib/i18n.ts` (tabla `es`, `:14-469`; `en` espejo desde `:471`);
errores backend → español amable (`lib/errors.ts`, p. ej. cámara/micrófono
denegados `:471-472,610-611`).

## Portada `#/` (`App.svelte:804-862`)

- Título serif + `Logo size=180` (`:822`) + gear Ajustes (`:817`, retorno
  portada) + banners error/aviso de captura rápida (`:825-841` + Reintentar
  implícito por recarga).
- 3 accesos: Foto (burst a «Capturas rápidas»), Grabar (entrevista),
  Lotes (`:842-861`, iconos 26). Sin versión (vive en Lotes).
- Capturas: `01`, `75` (fuente 1.3), `76` (3 botones), `74` (tema).

## Lotes `#/lotes` (`App.svelte:863-1000`)

- Brandbar (atrás a portada, marca Logo 22, gear con retorno lotes), versión
  (`:877`), estados loading / error+Reintentar / vacío / lista (`:879-900`).
- Fila: punto color + nombre + meta (n ítems · MB · fecha) + chevron + ⋮
  (`:901-930`); menú revela Renombrar (form inline Guardar/Cancelar +
  `form-error`, `:934-963`) y Borrar (deshabilitado con pista si hay ítems,
  `:951-961`).
- Crear: campo 100 carácteres + error vacío/largo + botón primario con plus
  (`:964-999`). Capturas `02`–`08`, `73`.

## Lote `#/lote/:id` (`App.svelte:1001-1136`)

- TopBar con subtítulo n ítems · MB; aviso bulk + Cerrar aviso (`:1053-1063`);
  error + Reintentar (`:1025-1043`); loader (`:1013`); ítem inexistente →
  error + link (`:1198-1205`).
- CAPTURAR: Documento/Foto/Entrevista con subtítulos (`:1067-1091`); aviso
  captura (`:1098-1103`); `BatchOcr` (botón + falta-modelo + progreso con
  Cancelar + resumen Reconocidos/Omitidos/Fallidos, `BatchOcr.svelte:279-320`);
  ÍTEMS RECIENTES: vacío / filas con thumb 52 o icono 24 + badge n páginas +
  título + tipo·fecha + chip estado/consentimiento + chip «Texto»
  (`:1106-1134`); Exportar fantasma abajo (`:1135`). Capturas `05`, `09`,
  `18`–`19`, `32`.

## Documento `#/documento/:id` (`DocumentScreen.svelte`)

- Botón «Capturar páginas» (sesión cámara, `:578`); error + GPS notice
  (`:580-587`); loader miniaturas (`:590`); páginas con héroe, «Página i de
  N · Ver en grande», badge original/editada + ✓ 12, chip «Texto», chip
  auto-corrigiendo/ok (`:615-645`); menú por página (`:659-765`):
  Subir/Bajar (18), Volver a sacar, Corregir automáticamente (con confirm
  «Reemplaza la edición actual» si hay edición), Reconocer texto (abre
  `OcrPanel` inline, `:767-783`), Borrar página en 2 taps (última protegida).
- Editor inline por página (`PageEditor`, `:784-824`); `FichaForm`
  (`:826`); «⋮ Mover a otro lote» + `MoveItemSheet` (`:829-852`);
  `ItemDelete` «Borrar documento» (`:853-861`); visor (`PhotoViewer`,
  `:862-876`) con Editar. Capturas `13`–`17`, `20`, `43`, `72`.

## Ficha (`FichaForm.svelte:225-310`)

- Entrevista: Participantes (nombre/rol Entrevistador/Entrevistado, Quitar,
  + Agregar) + chip «De la captura · revisar» con Confirmar por campo
  (`:226-287`); resto: Título, Descripción, Fecha, Autor, Lugar, Idioma,
  Procedencia, Temas (;), Derechos (texto o textarea, `:288-294`);
  Guardar ficha + error + «Ficha guardada.» (`:295-310`). Capturas `14`,
  `27`, `72`.

## OCR (`OcrPanel.svelte:164-233`)

- Cerrar; loading; sin modelo → aviso + link; ocupado → «Reconociendo
  texto…»; texto → etiqueta + textarea + parcial/fast + Copiar/Copiado +
  Volver a reconocer; error + Reintentar. Capturas `16`–`17`, `28`.

## Editor (`PageEditor.svelte:860-1210`)

- Atrás/adelante página, Cerrar/Listo, banner edición anterior (`:896`);
  seg Recorte/Perspectiva; manijas + hint; esquina inválida (`form-error`);
  avisos poca-seguridad/sin-página; Corrección con Reintentar; Enderezar
dial −10°…+10° + valor; Girar izq./der.; filtros Original/Realzado/B/N;
  Aplanar (ayuda, no-disponible, error); Guardando…/Guardado/error+Reintentar;
  Aplicar edición; Restablecer en 2 pasos. Capturas `21`–`25`.

## Foto `#/foto/:id` (`PhotoScreen.svelte:523-755`)

- Como documento de 1 página: Sacar foto (re-sesión), héroe + badge, menú
  (Volver a sacar, Corregir, Reconocer, Borrar foto en 2 taps), OCR inline,
  editor inline, mover, `ItemDelete` «Borrar foto», visor con zoom pinch +
  doble-tap (`PhotoViewer.svelte:160,242`, clamp `photo-viewer-math.ts`).
  Capturas `26`–`31`.

## Entrevista `#/entrevista/:id` (`InterviewScreen.svelte:1009-1400`)

- loading/error/degradado/reparado/conflicto/ajena-grabando/denegada
  (`:1010-1085`, denegada trae player + «¿Borrar la grabación…?» Sí/
  Conservar); interrupción por llamada + Continuar (`:1087-1099`);
  grabando/pausado: timer, REC, nivel, Pausar/Reanudar 28 + Detener 28,
  nota Marcador + «Marcar momento» (chip `m:ss · texto`), micrófono/avisos
  BT/espacio/interrupción, consentimiento Registrar/No-consiente
  (`:1101-1192`); previa: fórmula (con aviso corchetes), switches externa/
  nube, micrófono select, Empezar (`:1194-1242`); detenida: consentimiento
  strip, player `<audio>` nativo + «Escuchar desde el inicio»/Pausar +
  «Marcar consentimiento aquí» (con nombre quien-marca), switches, player,
  MARCADORES (vacío/lista), ficha final, mover, borrar (`:1244-1378`).
- `TranscriptPanel` (`:309-439`): loading; progreso fase+%+Cancelar;
  vacío «No se detectó habla…»; segmentos con hablante + Copiar + Volver +
  Borrar (ambos armados); editar textarea + Guardar/Cancelar; switch
  hablantes; errores (modelos → link Gestionar) + Reintentar.
- Capturas `33`–`42`, `44`; notif `45` (canal `capture_recording`,
  IMPORTANCE_LOW, `RecordingService.kt:2120-2126`; iconos framework
  `:2191-2227`; textos Grabando/En-pausa mm:ss, «Quedan ~N min»,
  «Grabación detenida…»).

## Exportar `#/exportar/:id` (`ExportScreen.svelte:482-921`)

- loading/error+Reintentar; resumen n exportar · m excluidos + aviso sin
  revisar; tabla Para exportar/Tamaño/Libre + filas tipo·título·revisión·MB;
  NO SE EXPORTAN con motivo; TODO-OK success; PC zip (Generar → nombre
  `lote-fecha-rev.pc.zip` + tamaño + Compartir/Guardar + errores/ok);
  paquete (Generar → `….entropia.zip` + Fecha/Huella/Tamaño + Sin confirmar +
  detalle inline: acuse 8-hex + Confirmar + errores + Borrar paquete armado);
  PAQUETES (n) con notas; detalle con itemsGone/bulk (candidatos, quedan,
  armado, hecho) y borrado zip armado. Capturas `46`–`51`.

## Ajustes `#/ajustes` (`SettingsScreen.svelte:537-948`)

TopBar con retorno; tarjetas: fórmula consentimiento (textarea 2000 +
  aviso corchetes + error/ok, `:549-587`), defectos ficha (5 campos +
  error/ok, `:588-628`), GPS (switch + ayuda + error permiso, `:630-651`),
  autocorrección (switches Documentos/Fotos + error, `:653-687`),
  procesamiento (seg Clásica/Inteligente/Avanzada + switches + avisos
  modelo + Gestionar modelos, `:689-856`), OCR auto (switch + error +
  aviso, `:858-891`), idioma ES/EN (banner ok, `:893-918`), licencias
  (nombre·licencia + URL + hash, `:920-934`), privacidad (URL visible +
  Abrir, `:936-948`). Capturas `52`–`63`.

## Modelos (`ModelsScreen.svelte:282-394`)

- Volver a Ajustes; loading/error+Reintentar; tarjeta por modelo (nombre,
  tarea·modo·MB, licencia, estado Instalado/Parcial/No/Dañado, Descargar/
  Actualizar/Cancelar/Instalar-desde-archivo/Borrar armado); espacio usado;
  error/aviso. Catálogo: orientación, bordes, aplanado, OCR, OCR rápido,
  transcripción voz, VAD, segmentación, huellas. Capturas `64`–`67`.

## Cámara nativa y permisos (conducta)

- `CameraXCaptureActivity.kt`: sesión documento/foto difieren solo en
  prefijo (`DOCUMENT_PREFIX`, `:146,202`); X cierra y borra sesión (`:53`);
  papelera visible ≥1 disparo, inhabilitada en `busy` (`:549-553`); Listo
  habilitado ≥1 (`BurstCapture.doneEnabled`); armado 5 s (`:129`); rotación
  persiste sesión (`:921-971`). Diálogos de permiso del sistema en inglés;
  denegados → banner + Reintentar (`08`, `68`–`71`); GPS → diálogo propio
  (inglés) y luego sistema (`54`–`56`). Sin vectores propios (ver
  Iconografía §2).

## Iconografía (completa)

### 1. Sistema web: `apps/mobile/src/lib/ui/Icon.svelte` (única definición)

- 24 iconos, nombres en el tipo `IconName` (`apps/mobile/src/lib/ui/Icon.svelte:11-34`).
- Render: `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor"
  stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">`
  (`Icon.svelte:71-80`). Color = texto heredado; tamaño por defecto 22
  (`Icon.svelte:73-78`, `size = 22`).
- `aria-hidden` salvo que se pase `title`, en cuyo caso `role="img"`.
- Estilo: trazo lineal 1.8 px, esquinas redondas; **rellenos solo** en
  `pause` / `play` / `stop` / `record` (punto) / `dots` / punto de `warning` /
  punto de `info` (`fill="currentColor" stroke="one"` en el propio path).

| Icono | Definición | Trazo / relleno | Tamaños renderizados y dónde |
|---|---|---|---|
| `back` | `:37` `M15 5l-7 7 7 7` | trazo | 22 defecto (TopBar atrás `TopBar.svelte:26`, lotes `App.svelte:864`, visor prev/next `PhotoViewer.svelte:265,275`, editor `PageEditor.svelte:868,883`); 18 (subir/bajar `DocumentScreen.svelte:668,676`, modelos `ModelsScreen.svelte:283`); 20 (export atrás `ExportScreen.svelte:782`); chevrons vía `.chev` (gira 180°, `app.css:639-647`) en filas de lote (`App.svelte:914`), visor (`PhotoScreen.svelte:585`), move-sheet (`MoveItemSheet.svelte:98`) |
| `settings` | `:38-39` engranaje (círculo r=3.2 + path) | trazo | 22 defecto: portada y Lotes (`App.svelte:817,878`) |
| `plus` | `:40` cruz | trazo | 22 defecto: «Nuevo lote» (`App.svelte:1016`); 20 «Agregar participante» (`FichaForm.svelte:268`) |
| `document` | `:41` hoja + 2 líneas | trazo | 26 tarjetas Capturar/portada (`App.svelte:856,1075`, `DocumentScreen.svelte:621` en thumb 28); 20 «Capturar páginas» (`DocumentScreen.svelte:578`); 18 OCR «Reconocer texto» (`DocumentScreen.svelte:710`, `PhotoScreen.svelte:668`, `BatchOcr.svelte:285`) |
| `photo` | `:42-43` marco + círculo + solapa | trazo | 26 tarjetas/portada (`App.svelte:845,1083`); 28 thumb visor (`PhotoScreen.svelte:563`); 20 «Sacar foto» (`PhotoScreen.svelte:540`); 18 «Volver a sacar» (`DocumentScreen.svelte:684`) |
| `interview` | `:44-45` micrófono | trazo | 26 tarjetas (`App.svelte:1091`); 18 micrófono o BT según entrada (`InterviewScreen.svelte:1178`) |
| `export` | `:46` subir + bandeja | trazo | 22 defecto «Exportar» (`App.svelte:1159`); 20 botones PC/paquete/compartir (`ExportScreen.svelte:559,597,631,674`) |
| `rotate-left` | `:47` arco + flecha | trazo | 20 «Girar izq.» (`PageEditor.svelte:1116`) |
| `rotate-right` | `:48` arco + flecha | trazo | 20 «Girar der.» (`PageEditor.svelte:1126`) |
| `crop` | `:49` recorte | trazo | 20 «Editar» del visor (`PhotoViewer.svelte:282`); 20 foto (`PhotoScreen.svelte` recorte) |
| `perspective` | `:50` trapecio | trazo | 18 «Corregir automáticamente» (`DocumentScreen.svelte:693`, `PhotoScreen.svelte:651`) |
| `check` | `:51` tilde | trazo | 20/18/16 botones y banners ok; 12 insignias «editada»/auto (`DocumentScreen.svelte:628,639`, `PhotoScreen.svelte:570,581`, `App.svelte:1137`, `ExportScreen.svelte:728`) |
| `close` | `:52` X | trazo | 22 defecto: cerrar visor (`PhotoViewer.svelte:256`), diálogos (`ItemDelete.svelte:84`, `FichaForm.svelte:256`, `ExportScreen.svelte:796,882,915`); 20 denegar consentimiento (`InterviewScreen.svelte:1187`); 18 cancelar modelo (`ModelsScreen.svelte:338`) |
| `trash` | `:53-54` cesto lineal + 2 ranuras | trazo | 20 «Borrar documento/foto» (`ItemDelete.svelte:60,75`), bulk export (`ExportScreen.svelte:868,901`); 18 «Borrar página» (`DocumentScreen.svelte:722`), «Borrar modelo» (`ModelsScreen.svelte:378`) |
| `pause` | `:55-56` 2 barras | **relleno** | 28 transporte (`InterviewScreen.svelte:1152`); 20 consentimiento (`InterviewScreen.svelte:1258`) |
| `play` | `:57` triángulo | **relleno** | 28 transporte/reanudar (`InterviewScreen.svelte:1154`); 20 continuar (`InterviewScreen.svelte:1095`), consentimiento (`InterviewScreen.svelte:1258`) |
| `stop` | `:58` cuadrado r=2.5 | **relleno** | 28 «Detener» (`InterviewScreen.svelte:1156`) |
| `record` | `:59-60` punto r=5 relleno + anillo r=8.75 | mixto | 26 «Grabar» portada (`App.svelte:853`); 20 empezar a grabar (`InterviewScreen.svelte:1239`) |
| `dots` | `:61` 3 círculos r=1.8 | **relleno** | 22 defecto / 20: menús «Más opciones» (`App.svelte:925`, `DocumentScreen.svelte:656`, `PhotoScreen.svelte:639`), «Mover a otro lote» (`DocumentScreen.svelte:836`, `PhotoScreen.svelte:720`, `InterviewScreen.svelte:1358`) |
| `flag` | `:62` bandera | trazo | 20 marcas (`InterviewScreen.svelte:1168,1289`) |
| `location` | `:63-64` pin | trazo | definido, sin uso detectado en `.svelte` |
| `bluetooth` | `:65` runa BT | trazo | 18 notas de entrada de audio (`InterviewScreen.svelte:1142,1147`) |
| `warning` | `:66-67` triángulo + punto relleno | mixto | 18 banners/notices en todas las pantallas; 16 compacto (modelos, editor) |
| `info` | `:68` círculo + punto relleno | mixto | 18 banners; 16 (`FichaForm`, modelos, editor); 12 chip «provisional» (`FichaForm.svelte:277`) |

Escala observada: 12 insignias/chips · 16 banners compactos · 18 banners/filas ·
20 botones · 22 defecto (top-bar, overflow, diálogos) · 24 iconos de tipo en
«Ítems recientes» (`App.svelte:1120`, `iconFor(item.itemType)`) · 26 tarjetas
Capturar/portada · 28 transporte y thumbs.

### 2. Cámara nativa: sin drawables vectoriales

`plugins/tauri-plugin-capture/android/src/main/res/` solo contiene
`xml/capture_file_paths.xml`: **no hay ningún drawable/vector de icono**.
Todos los "iconos" de `CameraXCaptureActivity.kt` son **glifos de texto** sobre
discos programáticos (`circleDrawable` / `ringDrawable`):

| Control | Glifo | Definición | Estilo renderizado |
|---|---|---|---|
| Cerrar | `✕` U+2715 | `CameraXCaptureActivity.kt:475` (const disco `CLOSE_DP = 48`, `:119`) | 18sp blanco sobre disco oscuro `#9907080C` (`:472-488`); etiqueta «Cerrar»/«Close» (`BurstCapture.kt:57-59`) |
| Miniatura + contador | foto real | `:284-305` | disco 60 dp (`DISC_DP`, `:116`); badge círculo 26 dp con n.º 12sp (`:297-305`, texto en `:571`) |
| **Eliminar última** | `🗑` U+1F5D1 | `DELETE_GLYPH`, `CameraXCaptureActivity.kt:128` (área `DELETE_TOUCH_DP = 48`, `:127`) | **emoji 18sp** blanco sobre disco `#9907080C` (`:590-607`); visible solo con ≥ 1 disparo, tenue/deshabilitado mientras graba (`:549-553`); etiqueta «Eliminar última»/«Delete last» (`BurstCapture.kt:63-64`). Capturas: `iconos-camara-papelera-1-foto.png`, `iconos-crop-papelera.png` — se ve una canastilla celeste de alambre (fuente emoji), ajena al sistema lineal |
| Armada | texto `¿Eliminar?` | `deleteConfirmDescription`, `BurstCapture.kt:71` | 14sp blanco sobre píldora roja `#B3261E` radio 24 dp, padding 16 dp, altura 48 dp; revierte a los 5 s (`DELETE_CONFIRM_TIMEOUT_MS`, `:129`; `:617-644`). Capturas: `iconos-camara-eliminar-armada.png`, `iconos-crop-eliminar-pill.png` |
| Obturador | sin texto | `makeShutter`, `:493+` (`SHUTTER_DP = 76`, `:113`) | anillo blanco + disco interior que se encoge al pulsar. Captura: `iconos-crop-obturador-listo.png` |
| Listo | `✓` U+2713 | `:328` (disco 60 dp `DISC_DP`) | 26sp; habilitado: disco `#9AA4C7`; deshabilitado: `#2A2E3A` + borde `#4A5060` (`:460-470`); etiqueta «Listo (n)» (`BurstCapture.kt:51-53`) |

Secuencia capturada en ráfaga de foto tras 1 disparo: lista →
`iconos-camara-rafaga-lista.png`; con papelera → `iconos-camara-papelera-1-foto.png`;
tras tocarla → `iconos-camara-eliminar-armada.png`; tras confirmar →
`iconos-camara-vacia-tras-eliminar.png` (disco oculto, `View.INVISIBLE`, `:551`).

### 3. Notificaciones de grabación: drawables del framework

`RecordingService.kt:2191-2195`: icono `android.R.drawable.ic_btn_speak_now`
(micrófono del sistema) + acción `android.R.drawable.ic_menu_close_clear_cancel`
«Detener»; mismo icono en aviso de espacio (`:2227`). Textos «Grabando/En pausa
mm:ss», «· Quedan ~N min de espacio», «Grabación detenida…». Sin captura del
shade (pendiente).

### 4. Marca

`Logo.svelte`: «e» geométrica propia (medio disco + cuenco), `viewBox 0 0 512 512`,
`fill="currentColor"`, tamaño defecto 34; héroe 180 en portada (`App.svelte:822`);
`.brand-mark` la envuelve en círculo suave (`app.css`). Capturas:
`iconos-portada.png`, `iconos-lotes.png`, `iconos-crop-lotes-fila.png`.

### 5. Patrones con icono

- `.icon-btn`: botón cuadrado 48 px (`app.css:411,427`; `--touch-min: 48px`,
  `app.css:110`).
- `.thumb`: caja 52 px con icono de tipo cuando no hay imagen (`app.css:52`).
- `.banner`: siempre icono 18 + texto (nunca solo color); `.chip.ok` igual
  (icono + texto, `app.css:41-42`).

### Capturas de esta sección (`capturas/iconos-*.png`)

Pantallas (720 px h.): `iconos-camara-rafaga-lista`, `iconos-camara-papelera-1-foto`,
`iconos-camara-eliminar-armada`, `iconos-camara-vacia-tras-eliminar`,
`iconos-portada`, `iconos-lotes`, `iconos-lote-detalle`, `iconos-documento`,
`iconos-documento-menu`, `iconos-mover-borrar`, `iconos-visor`, `iconos-editor`,
`iconos-entrevista`.
Primeros planos (resolución nativa): `iconos-crop-papelera` (emoji 🗑),
`iconos-crop-eliminar-pill` (¿Eliminar?), `iconos-crop-obturador-listo` (obturador + ✓),
`iconos-crop-cerrar-camara` (✕ nativa), `iconos-crop-lotes-fila` (chevron + ⋮),
`iconos-crop-portada-botones` (Foto/Grabar/Lotes), `iconos-crop-girar` (Girar izq/der),
`iconos-crop-player` (play + volumen + ⋮ nativos del `<audio>`),
`iconos-crop-borrar-peligro` (trash lineal + Borrar documento),
`iconos-crop-visor-cerrar` (X visor), `iconos-crop-mover-chevron` (chevrons sheet),
`iconos-crop-consent-check` (tilde consentimiento).

---

## Tokens de diseño usados (`apps/mobile/src/app.css`, solo oscuro)

- Color (`:71-89`): `--bg #07080c`, `--ambient #0a0c11`, `--surface #0d1017`,
  `--raised #12151d`, `--elevated #171a23`; texto `#e2e6ee`, secundario
  `#a5adbc`, muted `#7d8596`; acento `#9aa4c7`/hover `#b2bbd8`/soft 13 %;
  peligro `#e26f7f`, éxito `#79c39f`, aviso `#d8ad6a`, info `#86aef4`; hair
  `rgba(226,230,238,.14)`; `color-scheme: dark` (`:115`). Sin tema claro
  (captura `74` idéntica con sistema claro/oscuro).
- Radio (`:92-96`): 6/8/10/12/full. Espaciado 4–32 (`:99-106`). Tipo 11–30:
  xs 11 (eyebrow caps), sm 12, base 14, md 16, lg 18, xl 22, xxl 30
  (`:109-114`); serif solo títulos, sans sistema cuerpo (`:120-130`).
- Táctil: `--touch-min: 48px` (`:110`); botones base min-height 48 + radio 10
  (`:168-186`); primario en thumb-zone min-h 56 (`:521`); `.icon-btn` 48²
  (`:411,427`); thumb 52 (`:52` del catálogo); thumb-zone con safe-area
  (`:508-520`).
- Componentes (`:233-843`): `.page` columna centrada phone-first; `.topbar`
  sticky (título 22 serif + subtítulo); `.brandbar`; `.btn` primario/
  secundario/fantasma/peligro (`:451-487`); `.capture-row` 3 col + `.cap`
  (icono 26+); `.list/.row/.row-text/.row-actions/.batch-row/.batch-menu`;
  `.chip` (+`.ok`, siempre icono+texto); `.banner` 4 variantes (siempre
  icono 18 + texto); `.field/.input-mono/.switch-row/.seg`; `.card`;
  `.skeleton` shimmer; `.thumb-badge`; `.meter`.
- Cámara nativa: discos 48/60/76 dp, textos 12/14/18/26 sp, colores
  `#9907080C/#B3261E/#9AA4C7/#2A2E3A/#6B7280` (ver Iconografía §2).
