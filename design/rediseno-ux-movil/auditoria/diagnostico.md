# Diagnóstico UI/UX — app Android actual (T3/A3 · S3, S10)

Investigación con capturas del emulador (`auditoria/capturas/`, 76 PNG) y del
Samsung S22 real (`auditoria-s22/`, 31 PNG, 360×780 dp). Fuentes de código:
`apps/mobile/src/app.css`, `App.svelte`, `DocumentScreen` / `PhotoScreen` /
`InterviewScreen` / `ExportScreen` / `SettingsScreen` / `ModelsScreen` /
`FichaForm` / `OcrPanel` / `PageEditor` / `PhotoViewer` / `Icon.svelte` /
`lib/i18n.ts`, `lib/router.ts`, y cámara nativa
`plugins/tauri-plugin-capture/.../CameraXCaptureActivity.kt` +
`BurstCapture.kt` + `CapturePlugin.kt`.
Lo marcado como **(inferencia)** no se midió directo y hay que validarlo
en el rediseño.

## 1. Resumen ejecutivo (10 líneas)

1. Todo pesa lo mismo: un solo gris oscuro, textos chicos grises y ningún foco visual que diga qué importa en cada pantalla.
2. Capturar exige demasiados toques y queda lejos del pulgar: el documento pide 5+ toques desde la portada y las acciones de captura están arriba, con «Exportar» abajo.
3. Las pantallas son listas largas que se scrollean (lote, ítem, ajustes): la ficha mezcla 8+ campos con OCR, mover y un «Borrar» rojo enorme al final.
4. Los íconos no forman un sistema: trazo fino web contra glifos de texto en la cámara nativa, y el 🗑 emoji de «Eliminar última» (S10) se ve ajeno a todo.
5. Ajustes y Modelos hablan en técnico («Clásica/Inteligente/Avanzada», «Prudente/Decidido», 12 tarjetas repetidas) en vez de decir qué gana el usuario.
6. No hay modo claro, el diálogo propio de GPS sale en inglés si el sistema está en inglés y los permisos del sistema también están en inglés.
7. El reproductor de audio es el widget nativo `<audio>` con controles de ~32 dp, y la transcripción no se puede leer cómodamente con el audio.
8. Exportar habla en «Revisión 3 · 3.3 MB» y el emulador mostró una falla de pintado con bandas blancas (capturas `47`–`51`).
9. Borrar se confirma tocando dos veces sin mostrar qué se borra ni ofrecer deshacer; no hay snackbar de «Deshacer» en toda la app.
10. La marca es un logo abstracto grande con 3 botones chicos: no parece una herramienta de campo, parece una plantilla oscura.

## 2. Tabla de problemas (ordenada por gravedad)

Gravedad: **Crítica** = bloquea o hace perder trabajo. **Alta** = cuesta
siempre. **Media** = molesta seguido. **Baja** = detalle o caso borde.
Impacto = frecuencia × usuarios afectados.

| ID | Probl. | Evidencia | Norma | Impacto | Dirección |
|---|---|---|---|---|---|
| D01 | Capturar un documento exige 5+ toques desde la portada y no hay acceso directo (portada solo Foto/Grabar/Lotes) | emu `01,09`, `10`; S22 `01,03`; `App.svelte:842-861` (portada solo foto/entrevista), `router.ts:11-32` (8 rutas) | Nielsen eficiencia/flexibilidad; M3 “acción principal abajo” (referencias §3) | Alto: es la tarea central, todos los días | Una sola entrada «Capturar» abajo que elige tipo y lote al guardar |
| D02 | Acciones de captura arriba, lejos del pulgar; «Exportar» abajo pero como fantasma apagado | emu `09`, `05`; S22 `03,04,05` (barra «Exportar» tapa el último ítem); `App.svelte:1067-1135` | Ergonomía móvil / zona del pulgar; M3 barras de acción | Alto: cada lote, cada día | Acción primaria abajo en zona del pulgar; exportar como FAB/barra flotante |
| D03 | Pantalla de ítem = un scroll infinito que mezcla foto, chips, «Más opciones», OCR, ficha de 8+ campos, mover y «Borrar» | emu `13,14,26,27`; S22 `06,08,09` (ficha + Guardar + Mover + Borrar en una columna) | Nielsen minimalismo/carga; M3 revelado progresivo | Alto: cada ítem se revisa así | Separar ver / completar ficha / acciones peligrosas en pasos o pestañas |
| D04 | Ajustes = un scroll larguísimo de párrafos técnicos («Clásica/Inteligente/Avanzada», slider Prudente/Decidido, editor de fórmula con `{}` y `[]`) | emu `52-60`; S22 `20-24`; `i18n.ts:371,387-400` (textos de 60+ palabras) | Nielsen lenguaje del usuario, minimalismo; WCAG 3.1.5 nivel AAA (referencia) | Alto: configura una vez pero traba a todos | Modo simple por defecto con valores seguros; lo técnico plegado en «Avanzado» |
| D05 | Borrar (página, foto, entrevista, paquete) se arma con 2 toques sin nombre del ítem ni «Deshacer»; no hay snackbar en la app | emu `31`, `42`; S22 `11` («Tocá de nuevo para borrar»); `DocumentScreen.svelte:716-745` (armed state); grep snackbar = 0 resultados | Nielsen prevención/recuperación de errores; M3 «Snackbar con Deshacer» | Crítico cuando pasa: pérdida definitiva; aviso `i18n.ts:322` lo admite | Confirmar solo lo irreversible con nombre del ítem; resto con «Deshacer» |
| D06 | Cámara nativa casi vacía: sin indicador de modo (foto y documento se ven idénticas), sin guía de encuadre, ✕/✓/🗑 son glifos de texto | emu `10,11,12`; S22 `30,31` + `iconos-camara-*-controles` (modos idénticos); `CameraXCaptureActivity.kt:475,593,647` | Nielsen visibilidad del estado; consistencia | Alto: cada captura empieza a ciegas | Indicar modo + guía de encuadre + tira de páginas como Drive (referencias §2) |
| D07 | Ícono de «Eliminar última» es un emoji 🗑 (S10) ajeno al sistema lineal; usuario: «el cesto de basura es horrible» | `iconos-crop-papelera.png`, `iconos-camara-papelera-1-foto.png`; S22 `iconos-borrar-foto.png`; `CameraXCaptureActivity.kt:128` (`DELETE_GLYPH = "🗑"`), `:590-607` (render 18sp) | Consistencia; identidad propia (S7, S10) | Alto: se ve en cada ráfaga; daña marca | Set propio de íconos con eliminar diseñado (trazo, papelera sin emoji) |
| D08 | Reproductor de entrevista = `<audio>` nativo (play/volumen/⋮ del sistema, ~32×33 dp) + transcripto separado sin vínculo audible | emu `36`; S22 `14,15` + `iconos-player-entrevista.png` (96×99 px = 32×33 dp); `InterviewScreen.svelte:1052,1249,1310` (`<audio controls>`) | M3 zona táctil ≥ 48 dp; consistencia web/nativo; modelo Grabadora Pixel (referencias) | Alto: toda entrevista se escucha así | Player propio ≥ 48 dp con «tocar palabra salta al audio» |
| D09 | Exportar habla en técnico («Revisión 3 · 3.3 MB», «Sin confirmar», acuse de 8 hex) sin decir qué hacer después | emu `46-51`; S22 `17,18,19`; `i18n.ts:259,291-296` | Nielsen lenguaje del usuario, ayuda | Alto: cada entrega de material | Decir estado en criollo («listo para llevar», «falta el acuse») con un solo siguiente paso |
| D10 | Listas scrollean detrás de la barra de 3 botones y la barra fija «Exportar» tapa el último ítem | S22 `03,04,05` («Foto 00021/00030» medio tapadas), `19` (lista tras botones); `app.css:250` reserva `touch-min×2` pero el contenido igual queda debajo | Android borde-a-borde obligatorio desde Android 15 (referencias §1); M3 no combinar barra acoplada + nav abajo | Alto en S22 (3 botones): se pierde el último ítem | Respetar insets del sistema en listas y barra fija (no solo en `.thumb-zone`) |
| D11 | Sin jerarquía visual: un solo peso gris, subtítulos chicos grises por todos lados, sin foco | Todas; S22 `02,03,13`; `app.css:71-89` (una sola familia de grises, un solo acento `#9aa4c7`) | M3 type scale/expressive; Nielsen estética minimalista ≠ plana | Alto: todo cuesta más de leer | Escala con 3 niveles reales (título / dato / ayuda) y un solo foco por pantalla |
| D12 | Lote = lista plana de filas chicas (thumb 52 px) con subtítulos técnicos; 50 ítems son 50 filas iguales | emu `09`; S22 `03,04,05` (AGN 1912, 50 ítems, filas de 77 dp); `App.svelte:1106-1134` | Nielsen reconocimiento > recuerdo; modelo Fotos/Drive (referencias) | Alto: lotes reales tienen decenas de ítems | Grilla o agrupación por día/tipo con thumb grande y selección múltiple |
| D13 | Modelos = 9–12 tarjetas que repiten «Instalar desde archivo» + «Borrar» aunque todo esté instalado; jerga (VAD, segmentación, huellas) | emu `64-67`; S22 `26-29` (9 tarjetas + «Instalación cancelada»); `ModelsScreen.svelte:282-394` | Nielsen lenguaje, minimalismo; revelado progresivo | Medio-alto: asusta y no se toca | Una tarjeta «Modelos: listo / falta X» + detalle técnico plegado |
| D14 | Ficha con 8+ campos de texto grandes y vacíos (Título, Descripción, Fecha, Autor, Lugar, Idioma, Procedencia, Temas, Derechos) pide todo siempre | emu `14,27`; S22 `08,09,16`; `FichaForm.svelte:225-310` | Carga cognitiva; modelo Things/Todoist: captura en ≤ 2 toques (referencias) | Alto: cada ítem | Obligatorios mínimos (título, fecha, lugar) arriba; resto plegado |
| D15 | Entrevista exige entender 3 consentimientos (previa, grabando, ficha) + fórmula con `{}` y `[]` + switches externa/nube | emu `33,34,36,42`; S22 `14`; `InterviewScreen.svelte:1110-1242` (3 lugares) + `SettingsScreen.svelte:549-587` (fórmula 2000) | Carga cognitiva; errores | Alto: lo legal no admite error | Un solo momento de consentimiento guiado con palabras normales |
| D16 | Diálogo propio de GPS en inglés si el sistema está en inglés aunque la app esté en español (`Locale.getDefault`, no el idioma de la app) | emu `55` («Save the precise location…? NO/YES»); `CapturePlugin.kt:734-737` (`val spanish = Locale.getDefault().language == "es"`) | Nielsen consistencia; i18n | Medio: usuarios con sistema en inglés | Atar el idioma al de la app (`getLang()`), no al del sistema |
| D17 | Diálogos de permiso del sistema (cámara, micro) en inglés en una UI española, sin explicación previa en contexto | emu `68,70`; S22 no capturado (mismo flujo); `errors.ts:471-472,610-611` (banner posterior) | Android permisos en contexto (referencias §3) | Medio: primer uso = primer susto | Pedir en contexto explicando para qué («para fotografiar el documento») |
| D18 | Cámara foto y documento idénticas: el usuario no sabe en qué modo está ni qué va a pasar al dar «Listo» | S22 `30,31` + close-ups (mismos 3 controles, mismo layout); `CameraXCaptureActivity.kt:146,202` (sesiones difieren solo en prefijo) | Visibilidad del estado; prevención de errores | Medio-alto: fotos sueltas vs páginas | Título de modo + destino («va al lote X») + contador de páginas visible |
| D19 | «Listo (n)» apagado sin disparos no explica nada; la papelera aparece/desaparece sin aviso | emu `10,11,12`; S22 `30,31` (sin papelera con 0 fotos); `CameraXCaptureActivity.kt:549-553`, `:460-470` (done `#2A2E3A` apagado) | Visibilidad; consistencia | Medio | Estado vacío que diga «sacá la primera foto» + controles estables |
| D20 | Editor apila Recorte/Perspectiva + dial Enderezar con valor + Girar + filtros + Corregir + Restablecer en un scroll | emu `21-25`; `PageEditor.svelte:860-1210` | Revelado progresivo; modelo Snapseed/Lightroom (referencias) | Medio: cada corrección | Básico (recorte, giro, filtro) visible; perspectiva/enderezar en nivel 2 |
| D21 | Visor sin indicador de posición ni de zoom («Página 1 de N» solo en la pantalla anterior; zoom sin % ni reset) | emu `20,29,30`; `PhotoViewer.svelte:255-282` (solo X, ‹ ›, Editar) | Visibilidad del estado | Medio | «3 de 12» + % de zoom + doble-tap alterna 1:1 |
| D22 | «Más opciones» (⋮) esconde lo esencial (Subir/Bajar, Volver a sacar, Corregir, Reconocer, Borrar) en grilla 2-3 col | emu `15,28`; S22 `12`; `DocumentScreen.svelte:659-765` | Nielsen reconocimiento; eficiencia | Medio: acciones de cada página | Acciones frecuentes visibles; «más» solo para lo raro |
| D23 | Tres nombres para la misma acción según alcance: «Reconocer texto (del lote)» / «Reconocer texto» / «Volver a reconocer» | emu `09,16,17`; S22 `03,12`; `i18n.ts` + capturas-s22 §observaciones | Consistencia y estándares | Medio: confunde el alcance | Un verbo + objeto explícito («Reconocer las 3 páginas») |
| D24 | «Volver a Lotes» vuelve al lote, no a Lotes; «editada» minúscula junto a «Texto» capitalizado; «1 ítems» en singular | S22 observaciones + `08` (fecha truncada); `i18n.ts:31` (`backToBatches`), `:53` (`editada`), capturas-s22 («AGN 1916: 1 ítems») | Consistencia; calidad de microcopy | Medio: erosiona confianza | Auditoría de microcopy: un nombre por cosa, plural correcto, misma capitalización |
| D25 | Truncados con «…» en datos clave: fecha del lote, hash/URL de licencias, nombres de paquete | emu `08`; S22 `02` (fecha cortada), `24` (hash `a72a7cfd9ed…`, `moonshine-streamin…`); `.row-text` ellipsis (`app.css`) | Visibilidad; no ocultar datos que deciden | Medio | Segunda línea o wrap para fecha/hash; copiar con un toque |
| D26 | Sin modo claro: con sistema claro u oscuro la app se ve igual (solo oscura) | emu `74` (idéntica con night yes/no); `app.css:115,117` (`color-scheme: dark`), `index.html:7` (`content="dark"`) | M3 color dinámico/claro-oscuro; S6 lo exige | Medio: trabajo a pleno sol / usuarios que piden claro | Tema claro real + respetar sistema; no forzar `dark` |
| D27 | Mezcla de ~12 variantes de botón (primario/secundario/fantasma/peligro + icon-btn + cap + cover-shortcut + seg + filas + discos cámara + pill roja + controles `<audio>` nativos) | Todas; `app.css:451-487` (4 `.btn`), `411` (icon-btn), `cap`, `cover-shortcut`, cámara `CameraXCaptureActivity.kt:473-653`, audio `InterviewScreen.svelte:1052` | Consistencia; M3 (FAB/barra, no mezclar) | Medio: nada parece de la misma app | 3 acciones (primaria / secundaria / peligro) + 1 icon-button, en todos lados |
| D28 | Mezcla de ~11 tamaños de texto (11/12/14/16/18/22/30 web + 12/14/18/26sp nativo + mono 18) sin rol fijo: eyebrow 11px y captions 12px compiten | `app.css:109-114` (xs–xxl) + cámara `:475-653`; inventario §escala (12 insignias → 28 transporte) | M3 type scale; WCAG 1.4.4/1.4.10 | Medio: ruido tipográfico | 5 roles fijos (título/dato/acción/ayuda/mono-dato) y nada fuera de ellos |
| D29 | Contraste medido pasa pero se percibe lavado: muted `#7d8596`/bg `#07080c` = 5.40:1 y secondary `#a5adbc` = 8.87:1, pero en 11–12px gris fino todo se aplana (y deshabilitado con `opacity:.45` cae bajo 3:1) | `app.css:71-89,110,173` (tokens + `button:disabled opacity .45`); cálculo sobre tokens (ver §5) | WCAG 1.4.3 (4.5:1) y 1.4.11; M3 «nunca solo color» | Medio: lectura sostenida cansa | Subir cuerpo mínimo efectivo a 13–14 y reservar el gris chico solo para ayuda |
| D30 | Controles del player (~32×33 dp) y alto del switch (56×32) bajo 48 dp; el resto cumple (volver/engranaje/⋮/CAPTURAR/Confirmar/Mover/Borrar/obturador 76/Listo 60) | S22 `iconos-player-entrevista.png` (96×99 px = 32×33 dp) + mediciones capturas-s22 (reproducir/silenciar < 48); `app.css` switch 56×32 | M3/WCAG 2.2 meta 2.5.8 (mínimo 24×24; 48 dp Android) | Medio: play es el control más tocado | Player y switches a ≥ 48 dp de alto táctil |
| D31 | Densidad alta y pareja: filas 76–77 dp con divisores finos, padding 20 dp, todo pegado; sin aire entre secciones | S22 `02,03`; `app.css:555` (row 76px), `:52` (thumb 52), `:99-106` (espaciado 4–32) | M3 expressive (formasgrandes, aire); S6 | Medio | Agrupar por tarjetas/secciones con aire; una sola densidad de lista |
| D32 | Glifos ✕/✓/⋮/▶ como texto (cámara, player nativo) conviven con el set lineal web de 24 íconos (trazo 1.8, `Icon.svelte:71-80`) | `Icon.svelte:11-68` vs `CameraXCaptureActivity.kt:475,593,647` vs `<audio controls>`; `iconos-crop-*` | Consistencia; S10 | Medio: se nota el remiendo | Un set vectorial propio también en nativo (drawables, no texto) |
| D33 | Sin estados vacíos útiles: «Todavía no hay lotes/capturas» no dice que funciona sin internet ni ofrece el siguiente paso | emu `02,05,46`; `App.svelte:879-900` (empty) | M3 estados vacíos (referencias §3) | Medio: primera vez | Vacío con promesa («funciona sin internet») + 2 acciones |
| D34 | Carga y progreso dispares: skeleton genérico, «Reconociendo texto… 0 de 3», «Decodificando · 0 %», «Guardando…» transitorio sin %; errores solo con «Reintentar» | emu `18,19,24,39`; `App.svelte:879`, `BatchOcr.svelte:279-320`, `TranscriptPanel:309-439` | Visibilidad; M3 trabajos largos con notificación | Medio: OCR/transcripción tardan minutos | Progreso en línea + notificación + «Abrir/Compartir» al terminar |
| D35 | Sin «Deshacer» en ningún lado: borrar página/foto/marca/ítem, mover, restablecer editor — todo es irreversible o de 2 toques | grep snackbar/Deshacer = 0; `DocumentScreen:716-745`, `ItemDelete`, `ExportScreen:778,864,897` (armed) | M3 snackbar+Deshacer; prevención | Medio-alto por ansiedad | Deshacer para mover/borrar página/marca; confirmar solo borrado de lote/paquete |
| D36 | Ficha repite «De la captura · revisar» + «Confirmar» por campo: cada campo es una micro-tarea de 2 toques | emu `14`; S22 `08` + `iconos-chips-ficha.png` (342×147 px = 114×49 dp); `FichaForm.svelte:226-287` | Eficiencia; carga | Medio: fichas largas | «Confirmar todo lo revisado» + confirmar solo lo dudoso |
| D37 | GPS: switch + ayuda larguísima + diálogo de permiso + banner de error; dice «Apagado por defecto» con switch ON (S22) | emu `54,56`; S22 `21` (GPS «Prendido»); `SettingsScreen.svelte:630-651` | Minimalismo; correspondencia con el mundo real | Medio | GPS como parte de «Lugar» en la ficha, no como sección técnica |
| D38 | OCR/transcripción piden modelo con aviso técnico y link «Gestionar modelos»; el usuario no sabe qué descargar | emu `16,38`; `OcrPanel.svelte:164-233`, `TranscriptPanel:309-439` | Lenguaje del usuario; estados vacíos | Medio | «Bajá la voz en español (22 MB) para leer sin internet» con un botón |
| D39 | Entrevista: timer/REC/nivel + Pausar/Detener 28 + «Marcar momento» + nota + micrófono/BT + avisos todo junto durante la grabación | emu `34,35,44`; `InterviewScreen.svelte:1101-1192` | Carga en momento crítico (grabando) | Alto en uso: grabar con gente adelante | Grabando: Pausar/Detener/Marcar grandes; lo demás fuera o después |
| D40 | Transcripto = burbujas numeradas sin vínculo con el audio («tocar tramo salta al audio» no existe) ni renombrar hablante visible | S22 `15` (burbujas Hablante 1/2, «Copiar/Volver/Borrar»); emu `40,41`; `TranscriptPanel:309-439`, `InterviewScreen:700-721` (seek existe pero no se descubre) | Modelo Grabadora Pixel (referencias §2) | Medio: revisar 2 h de audio así duele | Tocar palabra = saltar al audio + renombrar hablante + buscar |
| D41 | Export: misma pantalla mezcla resumen, tabla Para exportar/Tamaño/Libre, NO SE EXPORTAN, PC zip, paquete, acuse y PAQUETES (n) | emu `47-51`; S22 `17-19`; `ExportScreen.svelte:482-921` | IA: una pantalla, una tarea | Medio | 3 pasos: qué viaja → generar → confirmar acuse |
| D42 | Falla de pintado en Exportar (capas duplicadas, bandas blancas al scrollear, persiste tras reinicio, `dump_pkg*.png` en /tmp/ux-audit) | emu `47-51` + capturas.md §Exportar; S22 no la muestra **(inferencia: bug del WebView del emulador, no de la app)** | Rendimiento/estabilidad visual | Medio si es solo emulador; Crítico si pasa en gama baja | Reproducir en S22 con scroll largo; si es overdraw, simplificar capas fijas |
| D43 | Profundidad 6 (portada→lotes→lote→ítem→visor→editor) con un solo «atrás» lineal; Ajustes recuerda retorno pero el resto no; sin atrás predictivo | `router.ts:21-101` (hash, sin preview); `App.svelte:710-727` (solo ajustes recuerda); swipe solo en visor (`swipe-nav.ts`, `PhotoViewer.svelte:48-127`) | Android atrás predictivo (referencias §1) | Medio: perderse es fácil | Atrás predictivo con preview + retorno al lote tras mover |
| D44 | Fuente 1.3 agranda todo (WebView) sin cortes en portada/lotes, pero sin prueba en ficha/editor/transcripto largo **(inferencia)** | emu `75` (solo portada verificada, «restaurado, verificado settings get») | WCAG 1.4.4 (200 %); escalado | Bajo-medio: accesibilidad | Probar 1.3 en ficha + editor + transcripto; nada truncado ni solapado |
| D45 | Marca genérica: título serif + «e» geométrica gigante + 3 botones chicos = plantilla oscura, no libreta de campo | emu `01`; S22 `01`; `App.svelte:822` (`Logo size=180`), `cover-*` (`app.css`) | Identidad propia S7; evitar «M3 violeta por defecto» (referencias §4) | Medio: primera impresión | Identidad editorial/táctil (referencias §4): serif + mono + un acento, sello de lote |
| D46 | Inconsistencia web vs nativo: set lineal 1.8 px + discos programáticos + drawables del framework en la notificación (`ic_btn_speak_now`) | inventario §Iconografía 1-3; `RecordingService.kt:2191-2227` | Consistencia | Bajo-medio | Un set + tonos de notificación propios |
| D47 | Notificación de grabación nunca vista en capturas (solo texto en inventario); no se sabe si informa tiempo/espacio ni si Detener es seguro | emu `45` (shade) + inventario §Entrevista; `RecordingService.kt:2120-2126` | M3 trabajos largos; seguridad en grabación | Medio: grabar 2 h a ciegas | Notificación con tiempo + espacio + Detener que no borra |
| D48 | Entrevista muestra «0:00/2:07 con AUDIO 2:08» (1 s de diferencia) y player 0:00/0:24 vs timer: números que no cierran | S22 `14` (cabecera 2:08 vs player 2:07); emu `36` | Confianza en los datos | Bajo pero corrosivo | Una sola fuente de duración en toda la pantalla |

## 3. Problemas por pantalla

- **Portada** (`01`, S22 `01`): D11 (sin foco, logo gigante), D45 (marca genérica), D01 (sin documento directo), D33 (sin promesa offline). Conserva: accesos abajo al alcance (D02 parcial).
- **Lotes** (`02-08,73`, S22 `02`): D11, D12 (filas planas), D25 (fecha truncada), D24 («1 ítems»), D33. Conserva: crear con validación inline, borrado bloqueado con explicación.
- **Lote** (`05,09,18,19,32`, S22 `03-05,13`): D02 (capturar arriba / exportar fantasma abajo), D10 (lista tras nav), D12, D23, D34 (BatchOcr). Conserva: subtítulo n ítems · MB, aviso sin-modelo con salida.
- **Cámara nativa** (`10-12,68,69`, S22 `30,31`): D06, D07 (S10), D17, D18, D19, D32. Conserva: ráfaga con contador, confirmación armada 5 s (`BurstCapture.kt:129`), rotación que persiste sesión.
- **Documento** (`13-17`, S22 símil foto `06-12`): D03, D22, D05, D38, D20 (vía editor). Conserva: badge original/editada + ✓, chip «Texto», última página protegida.
- **Foto** (`26-31`, S22 `06-12`): D03, D22, D05 (pill roja 2 toques), D36. Conserva: héroe + «Ver en grande», visor con zoom pinch + doble-tap.
- **Visor/Editor** (`20-25,29,30`): D21, D20, D35 («Restablecer» como único deshacer). Conserva: manijas + hint, dial con valor, filtros con preview, guardado silencioso.
- **Entrevista** (`33-42,44,45,70,71`, S22 `14-16`): D08, D15, D39, D40, D47, D48, D05 (bloqueada «Sí/Conservar»). Conserva: estados denominados (previa/grabando/pausa/detenida/bloqueada/denegada), marcas con nota, recuperación de interrupción.
- **Exportar** (`46-51`, S22 `17-19`): D09, D41, D42, D05 (bulk armado), D25. Conserva: motivos de exclusión visibles, huella + acuse, «Todo lo capturado viaja» cuando corresponde.
- **Ajustes** (`52-63`, S22 `20-25`): D04, D37, D16, D26, D24 (idioma conmuta todo). Conserva: ayudas honestas con mediciones reales (249 fotos, S22), «Gestionar modelos» con MB.
- **Modelos** (`64-67`, S22 `26-29`): D13, D38. Conserva: tarea·modo·MB + licencia por tarjeta, estados Instalado/Parcial/Dañado, espacio usado.

## 4. Qué funciona bien y hay que conservar

1. **Local-first real**: todo funciona sin internet; los vacíos y avisos lo dicen («…sin internet», «Todo lo capturado viaja»). Es el diferencial contra Lens/Drive (referencias §2).
2. **Editor táctil con red de seguridad**: manijas + hint, dial con valor, filtros con preview, autoguardado, «Restablecer» en 2 pasos, última página protegida, sesión de cámara que sobrevive a la rotación.
3. **Ráfaga honesta**: contador + miniatura, confirmación armada con timeout 5 s, borrado que avisa si el registro nunca viajó (`i18n.ts:322`).
4. **Entrevista que cuida lo legal**: consentimiento en 3 momentos, fórmula versionada, estados (bloqueada/denegada/degradada/reparada), recuperación de llamada, marcas con nota durante la grabación.
5. **Ayudas con mediciones, no humo**: «249 fotos», «1,2–1,7 s en S22», «margen 10 %» — la transparencia técnica es un activo; el problema es dónde vive (ajustes), no que exista.
6. **Accesibilidad base**: `role=status/alert`, `aria-label`s, foco visible (`app.css` `:focus-visible`), icon-btn 48 dp, thumb-zone con safe-area, fuente 1.3 sin cortes en lo probado.
7. **Export con trazabilidad**: huella 8 hex, acuse, «Sin confirmar», motivos de exclusión — el mecanismo es sólido; hay que traducirlo a criollo.

## 5. Métricas base (para comparar propuestas; medidas hoy)

Contrastes calculados sobre tokens (`app.css:71-89`) — fórmula WCAG
(relativa). Todos pasan 4.5:1 en papel; el problema es tamaño/peso,
no el ratio:

| Par | Ratio |
|---|---|
| texto `#e2e6ee` / bg `#07080c` | 16.00:1 |
| secundario `#a5adbc` / bg | 8.87:1 |
| muted `#7d8596` / bg | 5.40:1 |
| muted / surface `#0d1017` | 5.14:1 |
| muted / raised `#12151d` | 4.93:1 |
| acento `#9aa4c7` / bg | 8.11:1 |
| sobre acento (btn primario) | 8.11:1 |
| peligro `#e26f7f` / bg | 6.50:1 |
| deshabilitado (`opacity:.45`, `app.css:173`) | **~2.5:1 (inferencia, no pasa)** |

- **Toques desde frío**: foto = 3 (Foto → obturador → Listo); entrevista = 3
  (Grabar → Empezar → Detener); documento = 5+ (Lotes → lote → Documento →
  obturador → Listo); exportar = 5 (Lotes → lote → Exportar → Generar →
  Compartir/Guardar). Profundidad máxima: 6 niveles
  (portada→lotes→lote→ítem→visor→editor, `router.ts:11-32`).
- **Estilos de botón distintos**: 12 (primario, secundario, fantasma, peligro,
  icon-btn, cap, cover-shortcut, seg, fila/batch, discos cámara ×4, pill roja
  ¿Eliminar?, controles `<audio>` nativos). **Tamaños de texto**: 11
  (11/12/14/16/18/22/30 web + 12/14/18/26sp nativo + mono 18).
- **Táctiles < 48 dp**: 2 de ~25 tipos (~8 %): play/silenciar del player
  32×33 dp (S22 `iconos-player-entrevista.png`), alto del switch 32 dp
  (`app.css:945-958`). Resto verificado ≥ 48 (capturas-s22 §observaciones).
- **Pantallas / rutas**: 8 rutas hash; 9 secciones en Ajustes; 9–12 tarjetas
  en Modelos; ficha con 8+ campos; entrevista con 6+ estados; export con
  6 bloques. Sin tema claro (1 solo), sin snackbar/Deshacer (0 usos),
  diálogos propios en inglés bajo sistema EN: 1 (GPS, `CapturePlugin.kt:734`),
  del sistema: 2 (cámara, micro).
- **Conteo por gravedad**: Crítica 0 aislada (D05 roza), Alta 12
  (D01–D04, D06–D12), Media 26, Baja 10 — total **48 hallazgos**
  (D01–D48). Los 5 del resumen son D01, D02+D11, D03, D07+D32, D04+D13.

Hechos trazables a `capturas/*.png` (emulador, 76) y `auditoria-s22/*.png`
(S22, 31 + 8 close-ups `iconos-*`); código con `archivo:línea`.
Parent verificó en S22: peso gris único, captions chicos, sin foco, captura
arriba / Exportar abajo, lista plana con thumbs chicos, scroll único por
ítem, ajustes interminable, 12 tarjetas de modelos, cámara vacía sin modo,
✕/✓/🗑 como texto (🗑 emoji), listas tras la nav de 3 botones, export
técnico, diálogo GPS en inglés — todo confirmado arriba con IDs.
