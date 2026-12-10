# P2 · Captura primero (camera-native)

## Principios
1. El pulgar manda: obturador/REC de 76 dp abajo, todas las zonas táctiles ≥ 48 dp, nada esencial arriba.
2. Un solo color con significado: vermellón (`#FF4D00` en oscuro OLED, `#BD3600` en claro) solo para REC y estado activo; el resto monocromo.
3. El archivo espera plegado: el hub de cámara es la portada; el archivo vive en una hoja clara que se levanta (`peek` → ½ → completa).

## Arquitectura de información
```
Hub captura (DOCUMENTO · FOTO · ENTREVISTA + tira de revisión + consentimiento)
 └ Hoja Archivo (clara): últimas 3 capturas → crear/renombrar/borrar lotes → Lote
     ├ Lote: capturar (Doc/Foto/Audio) · OCR por lote (progreso/cancelar) · recientes · Exportar (3 pasos)
     ├ Documento: páginas (subir/bajar, auto-corregir, OCR copiar/re-ejecutar, borrar 2 taps) → Editor táctil / Visor zoom → Ficha → Mover/Borrar
     ├ Foto: héroe → Visor zoom / Editor táctil · OCR · Ficha → Mover/Borrar
     └ Entrevista: previa/consentimiento (Registrar / No consiente, mic/BT, copia externa/nube) → REC/pausa/marcas/llamada → reproductor propio + marcar consentimiento aquí + transcripción (fases/cancelar, hablantes, editar/borrar/vacía/sin modelo) → Ficha + Participantes
 Ajustes (9 secciones completas) · Modelos (catálogo de 9 + instalar desde archivo) · Permisos (cámara/micrófono/GPS) — desde el engranaje de la hoja.
```

## Navegación
Dial de modos con arrastre horizontal o toque + tira de revisión tras disparar (`Editar` / `Repetir` / `Borrar` / `Listo (n)`). Hoja de archivo con arrastre (`peek` / ½ / completa). Atrás con historial real en la barra de 3 botones SVG y en el gesto desde el borde izquierdo (Pointer Events en coordenadas relativas al teléfono); en el hub cierra primero modales, tira u hoja antes de salir.

## Sistema visual
OLED `#000000` + blanco `#F5F5F4` (19,25:1 AAA), atenuado `#B9B9BD` (10,74:1 AAA), señal oscura `#FF4D00` sobre `#000000` (6,31:1 AA), señal clara `#BD3600` sobre `#FFFFFF` (5,69:1 AA); hoja y pantallas claras grafito `#1A1C1E` sobre `#FFFFFF` (17,09:1 AAA), gris secundario `#5B5E63` sobre `#FFFFFF` (6,51:1 AA), peligro `#B3261E` sobre `#FFFFFF` (6,54:1 AA). Sans de sistema (`Google Sans, Roboto…`; en producción Roboto Flex), tipografía mínima ≥ 12 px sin excepciones, timer tabular 38/800. Iconos 100 % SVG propio en rejilla 24×24 (sin emojis ni glifos de texto, incluida la barra de 3 botones); eliminar última captura usa papelera geométrica con tapa y zona táctil 48×48 dp con confirmación armada 5 s. Movimiento 200/420 ms respetando `prefers-reduced-motion`; háptica `navigator.vibrate` (`VIRTUAL_KEY`, `LONG_PRESS`, `CONFIRM`) + pulso visual.

## Hallazgos D## que resuelve
D01/D02 (captura en 3 toques, acción abajo), D06/D18/D19 (modo visible, guía, contador, ráfaga), D07/D32 (set 100 % SVG, papelera refinada 48 dp con píldora armada 5 s y snackbar superior sin tapar el disparador), D03/D14/D20/D22 (tira + editor táctil completo + visor con zoom + ficha completa con confirmación), D05/D35 (snackbar Deshacer en todo lo reversible y borrado de lote bloqueado si tiene ítems), D08/D40 (reproductor propio 48 dp, tramo/marca → audio, consentimiento en detenida), D04/D13 (ajustes de 9 secciones y catálogo de 9 modelos con instalar desde archivo), D09/D41 (exportar en 3 pasos con excluidos, acuse 8-hex y paquetes anteriores), D10/D26 (insets, temas claro y oscuro AA reales), D15 (consentimiento guiado + interrupción por llamada).

## Ventajas
- Velocidad: documento, foto o entrevista desde frío en 2–3 toques; ráfaga con contador, eliminación rápida segura y `Listo (n)`.
- Jerarquía: un foco por pantalla, un único color con significado semántico y cobertura interactiva completa (42/42).
- Identidad cámara-pro genuinamente diferenciada del resto de las propuestas.

## Desventajas / riesgos
- El archivo queda bajo un gesto: el trabajo pendiente (OCR, acuses) requiere levantar la hoja → mitigado con el `peek` de 3 capturas recientes y el contador de lotes/ítems.
- Contraste visual marcado entre el hub OLED negro y la hoja blanca de archivo (intencional para separar captura de archivo).
- Entrevista exige modal de consentimiento previo antes de grabar: un toque extra a cambio de resguardo ético y legal.

## Viabilidad técnica
Tauri 2 + Svelte 5 + WebView: todo el prototipo es HTML/CSS/JS trasladable a componentes; CameraX ya existe y solo adapta el chrome (dial, tira, papelera vectorial en drawable de 48 dp). Hoja = bottom-sheet estándar; editor usa Pointer Events nativos livianos; vibración = API existente. Riesgo en gama baja: bajo — visor y overlays livianos sin desenfoque costoso, y modo de procesamiento `Clásica` disponible en Ajustes.
