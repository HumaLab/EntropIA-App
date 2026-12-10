# P1 · Libreta de campo (dirección editorial)

La app como **cuaderno de investigación**: identidad tipográfica (serif de presentación para lotes e ítems, sans humanista para UI, mono tabular para fechas, duraciones, GPS e IDs), papel marfil + tinta + un solo acento (sangre de buey en claro, ocre en «tinta de noche»), filetes, sellos de lote y miniaturas con borde de papel.

## Principios

El archivo manda: primero se lee, después se completa. Una pantalla, una tarea. Nada se pierde sin deshacer. El papel y la tinta dicen qué importa, no los colores de sistema.

## Arquitectura de información (árbol)

```
Cuaderno (accesos rápidos Foto/Grabar → «Capturas rápidas» y Lotes + diario por día)
Lotes (estante: tarjetas lomo/portada + crear con validación ≤ 100)
└─ Lote (capturar acá · OCR del lote con progreso/resumen · recientes · renombrar · borrar bloqueado/confirmado · exportar)
   ├─ Documento / Foto (página editorial: capturar/re-sacar · multipágina subir/bajar · corrección auto · OCR · ficha por secciones → barra Mover/Borrar)
   │  ├─ Visor (posición real, % zoom, doble toque 1:1, anterior/siguiente) · Editor (recorte manijas 48 dp, perspectiva, enderezar −10°/+10°, giro izq./der., filtros, aplanar, restablecer 2 pasos)
   │  └─ Cámara (cerrar X, conmutar Doc/Foto, guía, destino separado de miniaturas, ráfaga, eliminar última vectorial armado 5 s, Listo n SVG)
   ├─ Entrevista (previa consentimiento/BT/externa/nube → grabando/pausa/marcas/interrupción llamada/no consiente → detenida: player propio 48 dp + marcar consentimiento aquí + lector impreso con separar/renombrar hablantes, editar, volver a transcribir, borrar, estado sin habla y error falta modelo + ficha)
   └─ Exportar (1 resumen + tabla excluidos con motivo → 2 ZIP PC compartir/guardar + Paquete EntropIA con huella → 3 acuse 8-hex validado + paquetes anteriores con borrado armado)
Ajustes (5 defectos ficha · GPS · consentimiento · autocorrección docs/fotos · OCR auto · Clásica/Inteligente/Avanzada · Recorte Prudente/Decidido · idioma ES/EN · modelos · licencias URL+hash · privacidad URL+Abrir) → Modelos (catálogo de 9, espacio, descargar/actualizar/desde archivo/borrar armado) · Permisos denegados (cámara, micrófono, ubicación)
```

## Navegación

Inferior con 3 destinos (Cuaderno, Lotes, Ajustes) + botón **Capturar** realzado e integrado en la barra (sin solapar el último ítem de la lista) que abre la hoja Documento/Foto/Entrevista con chip del lote destino. Cabecera y barra de acciones viven en capas flex fijas fuera del contenedor de scroll (cero oclusión). Atrás del sistema (3 botones SVG con `aria-label`) + gesto desde el borde izquierdo con Pointer Events en coordenadas relativas al teléfono e historial real.

## Sistema visual

Claro marfil `#f6f1e5`/tinta `#20180f` (15.54:1) · oscuro noche cálida `#161210`/crema (15.28:1). Acento oxblood `#7c2128` (8.85) / ocre `#e0aa4e` (8.89); ayuda sepia 6.02/7.64; ok 4.52/10.39; aviso 6.85/12.19; peligro 6.70/7.48 (botón peligro oscuro con tinta `#161210` sobre `#e88a8a` = 7.48:1; claro `#ffffff` sobre `#a31f26` = 7.55:1). Todo AA en ambos temas. Iconos propios 1.5 px en rejilla `viewBox="0 0 24 24"` sin emojis ni glifos de texto, incluida la papelera lineal de cámara (S10) y la barra de 3 botones. Zonas táctiles ≥ 48 × 48 dp (incluidos switches, pista del reproductor, manijas de recorte y controles de marcadores/hablantes), texto ≥ 12 px sin excepciones, foco visible y `prefers-reduced-motion` respetado.

## Cómo resuelve los hallazgos graves (D01–D12)

D01/D02: accesos rápidos a «Capturas rápidas» en Cuaderno + botón Capturar integrado + barra fija Exportar en el lote. D03/D14: página editorial + ficha completa por secciones plegables con confirmación de «De la captura · revisar». D04/D13: ajustes en tarjetas con Clásica/Inteligente/Avanzada y Prudente/Decidido; catálogo completo de 9 modelos con instalación desde archivo y medidor de espacio vivo. D05/D35: deshacer en borrados reversibles y confirmación explícita en lote vacío y paquetes; última página protegida. D06/D18/D19: cámara con cerrar, modo conmutable, guía, destino limpio y tira de miniaturas sin superposición. D07/D32: set vectorial único SVG 24×24 incl. papelera de cámara. D08/D40: player propio con pista táctil de 48 dp + lector impreso con hablantes, edición y estados de error/sin habla. D09/D41: exportación guiada en 3 pasos con tabla de excluidos y validación de acuse 8-hex. D10: layout flex sin oclusión detrás de barras ni FAB. D11/D28: escala tipográfica ≥ 12 px en toda la interfaz. D12: estante con sellos y lomos de color.

## Ventajas / desventajas

Gana identidad memorable, lectura sostenida, modo claro real, cobertura completa del inventario y baja ansiedad (deshacer y confirmación clara). Sacrifica densidad (menos ítems por pantalla) y convención M3 estándar (requiere drawables propios en CameraX y componentes propios en WebView).

## Viabilidad técnica y riesgo en gama baja

Tauri 2 + Svelte 5 + WebView: CSS con custom properties por tema + SVG inline + transiciones Svelte sin dependencias externas. Lo más costoso es la cámara nativa: drawables vectoriales para cerrar/papelera/Listo en `CameraXCaptureActivity.kt` y alinear diálogos de permisos al idioma de la app (D16). Riesgo en gama baja: medio-bajo — sombras duras y filetes son baratos; shimmer y ecualizador respetan `prefers-reduced-motion`, y el layout flex evita sobrecoste de capas sticky.
