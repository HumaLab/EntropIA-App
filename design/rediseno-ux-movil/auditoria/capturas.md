# Capturas de la auditoría — app actual en emulador-5554

76 PNG (1080×2400 → 324×720, < 200 KB; `30-foto-visor-zoom` a 300×667 por peso),
numerados en orden de flujo. Contenido realista sembrado vía UI: lote
«Archivo General, caja 12» (documento 3 páginas, foto, 2 entrevistas),
«Entrevistas, Barrio Sur» (1 entrevista), «Fotos del taller 2024» (vacío).
Modelos instalados durante la sesión: Reconocimiento de texto (descarga),
Transcripción/VAD/Segmentación/Huellas (desde archivo). Sin commit.

Formato: archivo · pantalla · estado · cómo se llegó.

## Portada y lotes

- `01-portada-cover.png` · portada · inicial · launch fresh (clearState).
- `02-lotes-vacio.png` · Lotes · vacío («Todavía no hay lotes.») · tap Lotes.
- `03-lote-crear-teclado.png` · Lotes · teclado Gboard abierto sobre el campo ·
  tap «Nombre del lote».
- `04-lote-crear-nombre.png` · Lotes · nombre escrito · input + hideKeyboard.
- `05-lote-detalle-vacio.png` · lote · vacío («Todavía no hay capturas…») ·
  tap Nuevo lote.
- `06-lote-renombrar.png` · Lotes · menú de fila + formulario renombrar ·
  ⋮ → Renombrar.
- `07-lote-renombrado.png` · Lotes · renombrado · Guardar.
- `08-lotes-poblados.png` · Lotes · 3 lotes con contadores/espacio/fecha ·
  crear 2 lotes más.
- `09-lote-detalle-poblado.png` · lote · 3 ítems (doc/foto/entrevista) · abrir lote.
- `73-lote-borrar-bloqueado.png` · Lotes · aviso «Solo se puede borrar un lote
  vacío.» · ⋮ → Borrar en lote no vacío (no borra nada).

## Cámara nativa (documento y foto)

- `10-camara-documento.png` · cámara sesión · 0 disparos · Documento en lote.
- `11-camara-documento-2-paginas.png` · cámara · 2 disparos, «Listo (2)» ·
  2× Sacar foto.
- `12-camara-foto-rafaga.png` · cámara · 1 disparo foto, papelera visible ·
  Foto + Sacar foto. (Papelera y ¿Eliminar? en `iconos-camara-*`.)
- `68-permiso-camara-dialogo.png` · diálogo sistema «Allow EntropIA to take
  pictures and record video?» · fresh deny + Documento.
- `69-permiso-camara-denegado.png` · lote · banner «Permiso de cámara denegado.»
  + Reintentar · Don't allow.

## Documento

- `13-documento-paginas.png` · documento · 3 páginas, miniaturas · Listo (3).
- `14-documento-ficha.png` · documento · ficha (Título…) · scroll a Título.
- `15-documento-menu.png` · documento · «Más opciones» expandido (Subir/Bajar/
  Volver a sacar/Corregir/Reconocer/Borrar) · tap ⋮.
- `16-documento-ocr-sin-modelo.png` · OCR · aviso modelo no instalado + Cerrar ·
  Reconocer texto (sin modelo).
- `17-documento-ocr-texto.png` · OCR · «Texto reconocido» («o / C» de la escena
  sintética) + Copiar + Volver a reconocer · con modelo instalado.
- `18-lote-ocr-progreso.png` · lote · «Reconociendo texto… 0 de 3» + Cancelar ·
  Reconocer texto del lote.
- `19-lote-ocr-resumen.png` · lote · «Reconocidos: 0 · Omitidos: 3…» ·
  fin del lote.
- `72-ficha-guardada.png` · documento · banner «Ficha guardada.» · Guardar ficha.

## Visor y editor

- `20-visor-pagina.png` · visor página · X, ‹ ›, Editar · tap imagen.
- `21-editor-recorte.png` · editor · Recorte, manijas, Enderezar 0.0° · Editar.
- `22-editor-perspectiva.png` · editor · Perspectiva, 4 esquinas · seg.
- `23-editor-enderezar.png` · editor · dial, Girar izq./der., filtros,
  Corregir automáticamente, Restablecer · scroll.
- `24-editor-girado.png` · editor · imagen girada 90° + «Guardando…» ·
  Girar izq. (autoguardado; luego revertido).
- `25-editor-blanco-negro.png` · editor · filtro B/N activo + «Guardando…».

## Foto

- `26-foto-pantalla.png` · foto · héroe, «original», ⋮, FICHA · abrir foto.
- `27-foto-ficha.png` · foto · ficha · scroll Guardar ficha.
- `28-foto-menu.png` · foto · menú (Corregir/Reconocer/…) · tap ⋮.
- `29-foto-visor.png` · visor foto · X + Editar · tap imagen.
- `30-foto-visor-zoom.png` · visor · zoom doble-tap (imagen ampliada) ·
  doubleTapOn.
- `31-foto-borrar-armado.png` · foto · «Tocá de nuevo para borrar» ·
  Borrar foto.
- `32-lote-tras-borrar-foto.png` · lote · sin la foto (doc + 2 entrevistas).

## Entrevista

- `33-entrevista-previa.png` · entrevista nueva · «Empezar a grabar» · crear.
- `34-entrevista-grabando.png` · grabando · timer, REC, Pausar/Detener ·
  Empezar.
- `35-entrevista-pausada.png` · en pausa · Reanudar · Pausar.
- `36-entrevista-reproductor.png` · detenida · player 0:00/0:24, consentimiento
  otorgado · Detener.
- `44-entrevista-marcador-nota.png` · grabando · nota «Ruido de fondo» escrita ·
  tap Marcador + texto.
- `37-entrevista-marcadores.png` · detenida · chip «0:21 · Ruido de fondo» en
  MARCADORES · Detener (marca conservada).
- `38-entrevista-transcripcion-reposo.png` · TRANSCRIPCIÓN · Transcribir +
  Separar hablantes + «No se detectó habla…» (corrida previa) · scroll.
- `39-entrevista-transcripcion-progreso.png` · transcribiendo · «Decodificando
  · 0 %» + barra + Cancelar · Transcribir.
- `40-entrevista-transcripcion-vacia.png` · transcripta · «No se detectó habla
  en el audio.» (micrófono casi en silencio, resultado esperado) · fin job.
- `41-entrevista-transcripcion-hablantes.png` · con Separar hablantes ON ·
  «Decodificando · 0 %» · Transcribir (el audio sin habla termina igual de
  vacío; la fase «Separando hablantes» no se alcanzó a capturar).
- `42-entrevista-bloqueada.png` · consentimiento denegado · «CONSENTIMIENTO:
  NO CONSIENTE», aviso bloqueo, aviso viaje, player, «¿Borrar la grabación y
  la entrevista?» Sí/Conservar · No consiente (detiene la grabación).
- `43-mover-hoja.png` · hoja «MOVER A…» con lotes destino + Cancelar ·
  ⋮ Mover a otro lote.
- `70-permiso-microfono-dialogo.png` · diálogo «Allow EntropIA to record
  audio?» · Empezar a grabar (deny).
- `71-permiso-microfono-denegado.png` · entrevista · «Permiso de micrófono
  denegado.» · 2× Don't allow + Empezar.
- `45-notificacion-grabacion.png` · shade · «Grabación en curso / Grabando
  00:00:17» + Detener + chip mic · grabar + expandir notificaciones.

## Exportar

- `46-exportar-vacio.png` · export · «0 para exportar», «No hay contenido…»,
  «Todo lo capturado viaja…», PC y paquete, PAQUETES (0) · lote vacío.
- `47-exportar-resumen.png` · export · «2 para exportar · 1 excluido», aviso
  sin revisar, lista con revisión/tamaño, NO SE EXPORTAN (consentimiento
  pendiente) · lote con contenido.
- `48-exportar-pc.png` · export · zip `…-0026.pc.zip`, «Tamaño del paquete
  0.7 MB» · Generar archivos para la PC.
- `49-exportar-paquete.png` · export · `….entropia.zip`, Fecha, Huella
  ea5688622, «Sin confirmar» · Generar paquete.
- `50-exportar-detalle.png` · paquete · detalle expandido: huella, tamaño,
  prompt de acuse, input, Confirmar acuse, Borrar paquete · tap fila.
- `51-exportar-acuse-error.png` · paquete · input «xyz» + «El código tiene que
  tener 8 caracteres hexadecimales.» · Confirmar acuse.

## Ajustes y modelos

- `52-ajustes-consentimiento.png` · fórmula, textarea, aviso corchetes,
  versión, Guardar · Ajustes.
- `53-ajustes-defectos.png` · datos por defecto (Nombre/Lugar/…) · scroll.
- `54-ajustes-gps.png` · «GPS · Apagado» + ayuda + switch · scroll.
- `55-ajustes-gps-dialogo.png` · diálogo propio «Save the precise location in
  photos and documents? NO/YES» (en inglés aunque la app está en español) ·
  switch GPS.
- `56-ajustes-gps-denegado.png` · banner «No se pudo prender el GPS: permití
  la ubicación precisa…», GPS sigue Apagado · NO.
- `57-ajustes-autocorreccion.png` · Documentos/Fotos + ayuda · scroll.
- `58-ajustes-procesamiento.png` · Clásica/Inteligente/Avanzada, switches
  neuronales, Gestionar modelos (103.6 MB) · scroll.
- `59-ajustes-ocr-auto.png` · switch + aviso modelo · scroll.
- `60-ajustes-idioma.png` · Español/English · scroll.
- `61-ajustes-ingles.png` · Settings en inglés (CONSENT FORMULA…) · English.
  (Idioma restaurado a Español después; `f_lotes_es_restored` lo prueba.)
- `62-ajustes-licencias.png` · MakeACopy/Moonshine/Silero/pyannote/WeSpeaker
  con URL y hash · scroll.
- `63-ajustes-privacidad.png` · URL visible + Abrir en el navegador + pie
  versión · scroll.
- `64-modelos.png` · tarjetas (tarea · modo · MB, licencia, estado,
  Descargar/Instalar) · Gestionar modelos.
- `65-modelos-ocr-instalado.png` · «Reconocimiento de texto ✓ Instalado» +
  Borrar · descarga OK.
- `66-modelos-transcripcion.png` · Transcripción/VAD antes de instalar · scroll.
- `67-modelos-instalados.png` · Segmentación/Huellas ✓, «Modelo instalado.»,
  103.6 MB · installs por picker.

## Sistema

- `74-tema-oscuro-sistema.png` · portada con `night yes`: idéntica (la app es
  solo oscura; `app.css` fija `color-scheme: dark`). Restaurado a `no`.
- `75-fuente-130.png` · portada con `font_scale 1.3` (títulos y accesos
  agrandados). Restaurado a 1.0 (verificado `settings get`).
- `76-navegacion-3-botones.png` · portada con barra ◀ ● ■
  (`overlay enable …threebutton`). Restaurado a gestual (`navigation_mode` 2,
  threebutton `disable`, verificado).

## Observaciones factuales por pantalla (sin diagnóstico)

- Portada: título serif 30, logo 180, 3 accesos abajo (alcance pulgar), gear
  arriba-der. Sin versión visible (está en Lotes).
- Lotes: filas con punto color + nombre + meta 2 líneas + chevron + ⋮;
  crear exige nombre (error inline); renombrar inline; borrado bloqueado si
  hay ítems (aviso, sin diálogo); meta de fecha truncada con «…» (`08`).
- Lote: tarjetas CAPTURAR 3 columnas; OCR deshabilitado con aviso cuando falta
  modelo; filas con thumb 52 o icono 24 + pills («3 páginas», «Texto»,
  consentimiento); Exportar fantasma abajo.
- Cámara: visor virtualscene; barra [miniatura+contador | papelera |
  obturador | ✓]; papelera invisible con 0 disparos; «Listo (n)» apagado sin
  disparos; diálogos de permiso del sistema en inglés.
- Documento/foto: héroe + «Página 1 de N · Ver en grande» + badge
  original/editada + chip «Texto»; menú ⋮ expande grilla 2-3 col; ficha larga
  (8+ campos) antes de Guardar; borrados en 2 taps sin nombre del ítem.
- Visor: solo X, ‹ ›, Editar; sin indicador de zoom ni de posición.
- Editor: seg Recorte/Perspectiva; dial Enderezar con valor; Girar/Filtros/
  Corregir/Restablecer apilados; «Guardando…» transitorio; errores inline.
- Entrevista: estados previa/grabando/pausa/detenida/bloqueada/denegada por
  permiso; consentimiento en 3 lugares (previa, grabando, ficha); player =
  widget `<audio>` nativo (play/volumen/⋮ del sistema); marcas solo grabando;
  MARCADORES solo lectura después; transcripción con % + Cancelar; vacío
  silencioso dice «No se detectó habla».
- Exportar: resumen con conteos y motivos de exclusión (truncados con «…»);
  PC y paquete generan zips con nombre `lote-fecha-rev`; paquete con huella
  8 hex, estado Sin/Confirmado, acuse de 8 hex; **pantalla con glitch de
  pintado**: capas duplicadas y bandas blancas al hacer scroll
  (`47`–`51`, persiste tras reinicio, ver `dump_pkg*.png` en /tmp/ux-audit).
- Ajustes: 9 secciones en scroll largo; fórmula con placeholders {} y []
  + aviso; switches con ayudas extensas; modelos con tamaños/licencias;
  diálogo GPS propio en inglés; idioma ES/EN conmutabe.
- App solo oscura: con sistema claro u oscuro se ve igual; iconos de estado y
  barras del sistema sí cambian.
- Fuente 1.3: todo escala (WebView), sin cortes en portada/lotes.
- 3 botones: sin solape con acciones (thumb-zone respeta safe-area).

## No capturado (y por qué)

- Transcripción con segmentos/hablantes reales: el micrófono del emulador
  (`-no-audio`) solo da casi-silencio; inyectar voz no es posible por adb y el
  APK release no admite `run-as`. Fase «Separando hablantes» tampoco alcanzada
  (el VAD sin habla termina antes).
- Borrado en bloque + aviso «Borrado en bloque.» en lote: exige acuse
  confirmado con código del EntropIA de escritorio (importación real).
- Share sheet / SAF «Guardar en carpeta» / navegador privacidad: salen de la
  app; a propósito no tocados (en su lugar, tarjetas de resultado in-app).
- Texto completo de licencias: filas no tocadas (evitar navegación externa).
- GPS prendido: sin fix en emulador y permiso denegado a propósito.
- Borrado de página / Borrar paquete armados: no disparados (se capturó el
  armado de foto y el diálogo de entrevista bloqueada).
- Teclado sobre ficha (solo sobre crear-lote), toast de copiado, aviso de
  espacio bajo en grabación, interrupción por llamada, cambio de micrófono:
  estados azarosos o que exigen hardware/llamadas.
