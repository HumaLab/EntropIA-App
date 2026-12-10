# Auditoría y rediseño UI/UX móvil (Android)

Etapa de investigación, auditoría, diagnóstico y prototipado. **No se toca código de producción** hasta acordar una dirección. Diseños en `design/rediseno-ux-movil/`.

## Specs

- S1 (textual, resumen fiel del pedido): «revisión integral y minuciosa de la interfaz y la experiencia de usuario (UI/UX) de la aplicación móvil para Android, con capturas de pantalla de todas las vistas, componentes, menús y flujos de interacción. Actualmente, considero que la experiencia de usuario es bastante deficiente».
- S2 Auditoría con capturas reales de todas las vistas, componentes, menús, diálogos y estados, tomadas en el emulador (nunca en el teléfono físico).
- S3 Diagnóstico de problemas UI/UX ordenado por gravedad e impacto.
- S4 Análisis comparativo de apps Android de referencia y de Material Design 3, sin limitarse a sus componentes por defecto.
- S5 Entre 4 y 8 propuestas de rediseño: sistemas de diseño completos, genuinamente distintos (no variaciones de color), prototipos de alta fidelidad e interactivos, sobre dimensiones reales de smartphones Android, mobile-first. Cada una cubre **todas** las funciones actuales sin quitar ninguna.
- S6 Cada propuesta contempla: arquitectura de información y jerarquía; navegación móvil (barras inferiores, menús, paneles contextuales); ergonomía y uso con una mano; tamaño, ubicación y separación de los elementos táctiles; uso del espacio; tipografía, iconografía, espaciado y paleta; consistencia; adaptación a tamaños y densidades; gestos, microinteracciones, animaciones y háptica; estados de carga, proceso, error, éxito y vacío; accesibilidad y contraste; modo claro y oscuro; menor carga cognitiva; integración de cámara, micrófono, archivos y permisos; navegación gestual y botones del sistema; rendimiento en gamas distintas.
- S7 Identidad propia, moderna, minimalista, elegante, fluida, intuitiva y prémium; nada de aspecto genérico, plantilla o web adaptada.
- S8 Entregables: (1) auditoría con capturas; (2) diagnóstico por gravedad; (3) análisis de referencias; (4) 4-8 propuestas; (5) evaluación comparativa de ventajas, desventajas y viabilidad técnica; (6) recomendación fundamentada (o qué combinar).
- S10 (textual, durante la auditoría): «los iconos son feos, en particular el de eliminar yultima foto, el cesto de basura es horrible». Toda propuesta define un set de íconos propio y coherente, con especial cuidado en el de eliminar (cámara: eliminar la última toma).
- S11 (textual): «falta el mismo formato que el actual pero mejorado y refinado, hacelo pro favor y sulao como el 07». Propuesta 07: misma estructura, navegación y estética de la app actual («Archivo nocturno»), refinada y corrigiendo los hallazgos del diagnóstico.
- S12 Decisión del usuario (canvas, handoff): implementar `design/rediseno-ux-movil/07-archivo-refinado.html` («Archivo nocturno refinado»). Las otras seis quedan como alternativas.
- S13 Decisión del usuario: tema «Sigue al sistema + opción en Ajustes (Recomendado)»: por defecto el modo del teléfono, en Ajustes Sistema/Claro/Oscuro; la cámara nativa queda siempre oscura.
- S14 Decisión del usuario: «Sí, Deshacer real (Recomendado)»: borrar ítems, páginas y modelos con aviso «Deshacer» de 10 s y borrado diferido (si la app se cierra antes, se completa al volver); lotes y paquetes siguen con confirmación.
- S9 No avanzar con la implementación hasta evaluar y acordar una dirección.

## Tasks

| ID | Qué | Specs | Estado |
|---|---|---|---|
| A1 | Inventario de funciones y capturas de todas las vistas en el emulador → `design/rediseno-ux-movil/auditoria/` | S2 | hecha |
| A2 | Análisis de referencias Android y M3 → `design/rediseno-ux-movil/referencias.md` | S4 | hecha |
| A3 | Diagnóstico por gravedad → `design/rediseno-ux-movil/auditoria/diagnostico.md` | S3 | hecha |
| P1-P6 | Seis propuestas interactivas `design/rediseno-ux-movil/0N-*.html` (360×780 dp, S22) | S5-S7 | en curso |
| P7 | Propuesta 07 «Archivo nocturno refinado» `design/rediseno-ux-movil/07-archivo-refinado.html` | S11, S5-S7, S10 | en curso |
| I0 | Terminar la corrección del prototipo 07 (es la especificación) | S12, S11 | hecha (autoverificada; la verificación independiente se cortó por cuota) |
| I1 | Tokens del 07 (oscuro ajustado + tema claro nuevo), escala de 6 tamaños, íconos redibujados (41, cesto nuevo), selector de tema | S12 | hecha (255d003) |
| I2 | Componentes: aviso con Deshacer, hoja inferior, pestañas, chips de estado, interruptor, botón «armado», reproductor | S12 | hecha (d762b3c) |
| I3 | Portada, Lotes y Lote (barra de captura abajo, filas con estado, menú del lote en hoja) | S12 | hecha (cb59be5) |
| I4 | Documento, Foto, Visor, Editor y Ficha (pestañas Contenido·Texto·Ficha, ficha agrupada, borrar con Deshacer) | S12 | pendiente |
| I5 | Entrevista, transcripción y reproductor | S12 | pendiente |
| I6 | Exportar, Ajustes (índice), Modelos (lista compacta), Licencias | S12 | pendiente |
| I7 | Cámara nativa (modo, destino, contador, tira, cesto vectorial, aviso de 5 s) y pantallas de permiso denegado | S12, S10 | parcial (10bcd78): falta el nombre del lote destino y los permisos (web) |
| I8 | Textos es/en y flujos E2E; suite completa | S12 | pendiente |
| E1 | Evaluación comparativa y recomendación → `design/rediseno-ux-movil/evaluacion.md` | S8 | pendiente |

## Log

- L1 Pedido del usuario (S1). Antecedente: `odd/tasks/rediseno-tactil.md` (dirección «Archivo nocturno», ya implementada en R1-R14). `design/system.md` está desactualizado respecto de `apps/mobile/src/app.css`; las propuestas nuevas se apartan a propósito de esos tokens y la auditoría lee `app.css` directamente.
- L2 El usuario conectó el S22 y autorizó capturas («ya te conecté el s22 para las capturas, avanti»): solo lectura sobre sus datos reales (navegar, abrir y cancelar; nada de crear, borrar, grabar, editar ni cambiar ajustes del sistema). Capturas del emulador en `auditoria/`, del S22 en `auditoria-s22/`. Referencias en `design/rediseno-ux-movil/referencias.md` (A2 hecha).
- L3 Observación del usuario (S10): íconos feos, sobre todo el cesto de «Eliminar última» en la cámara.
- L4 Auditoría: 76 capturas del emulador (`auditoria/capturas/`, con claro/oscuro, letra 1,3 y navegación por gestos y 3 botones) y 31 del S22 + primeros planos de íconos; `inventario.md` y `capturas.md`. El cesto de la cámara es el emoji 🗑 como texto (`CameraXCaptureActivity.kt:128`); la cámara no tiene íconos vectoriales. Diagnóstico: 48 hallazgos (12 altos, 26 medios, 10 bajos) en `auditoria/diagnostico.md`. Brief común en `design/rediseno-ux-movil/brief.md`; seis direcciones en paralelo: 01 Libreta de campo, 02 Captura primero, 03 Tierra expresiva, 04 Una mano, 05 Flujo guiado, 06 Instrumento.
- L5 Propuesta 07 «Archivo nocturno refinado» (S11). Verificación independiente de las siete (Gemini; el verificador de Claude se cortó por límite de cuota) en `design/rediseno-ux-movil/verificacion.md`: cobertura ✓/◐/✗ P1 23/18/1, P2 8/20/14, P3 22/18/2, P4 25/14/3, P5 17/21/4, P6 13/29/0, P7 12/25/5; defectos graves: navegación de P1 rota por una variable que tapa `go()`, notas de diseño (D##) dentro del teléfono en P4 y P7, emojis/glifos como íconos en P2-P5, texto < 12 px y casillas de 24 px en P6, contraste < AA en estados puntuales, crashes en Exportar (P4) y Modelos (P5). Pasada de corrección según `correcciones.md`, una por propuesta, en paralelo.
- L6 Gemini se quedó sin cuota a mitad de la corrección de 05, 06 y 07 (quedaron a medias). Con Claude se retomaron.
- L7 Handoff: el usuario eligió `design/rediseno-ux-movil/07-archivo-refinado.html` (canvas: Chosen); 01-06 quedan como alternativas. Se cancelaron las correcciones de 05 y 06 y la re-verificación de 01-04 para priorizar 07; la evaluación comparativa (E1) queda pendiente con lo ya medido en `verificacion.md`. La implementación espera a que termine la corrección de 07, que es la especificación.
- L8 Mapa de implementación del 07 (explorador): ocho etapas I1-I8. Requieren algo más que interfaz: borrar con Deshacer (borrado diferido de ítems y modelos), la cámara nativa (Kotlin) y las rutas de permisos. Las pruebas E2E que seleccionan por texto se actualizan en I8.
- L9 Rama `feat/rediseno-07`. Las capturas del S22 (`auditoria-s22/`) quedan fuera del repositorio porque muestran datos reales del usuario.
- L10 I1 (255d003): tokens del 07 en `app.css` (oscuro ajustado, claro completo, 6 tamaños, 180 ms), `theme.ts` (Sistema/Claro/Oscuro, sigue el cambio del sistema en vivo, sin parpadeo al arrancar) con 9 tests, fila «Tema» en Ajustes, íconos redibujados con los nombres viejos como alias. vitest 974, svelte-check 0, E2E smoke 3/3. Pendiente para I7: en tema oscuro los íconos de la barra de estado del sistema quedan oscuros (hace falta ajustar la apariencia de las barras desde Kotlin).
- L11 I2 (d762b3c): `snackbar.ts` + `Snackbar.svelte` (Deshacer 10 s, uno a la vez), `pending-deletes.ts` (borrado diferido persistente con recuperación al arrancar, S14), `BottomSheet`, `Tabs`, `Chip`, `Player` + `player-math.ts`; 44 tests nuevos. vitest 1017, svelte-check 0, E2E smoke 3/3 (un primer intento falló por el driver de Maestro, sin aserción de la app). Las pantallas se conectan en I3-I6.
- L12 I7 (10bcd78): cámara con píldora de modo, cerrar y cesto vectoriales (sin emoji ni glifos), «Listo (n)», aviso «¿Eliminar la última toma? (5 s)» con «Sí, eliminar» y barra que se vacía; barras del sistema claras en la cámara y, en la app, según el tema de la web (MainActivity lee `dataset.theme`). Kotlin 840. E2E 04 y 05 pasan; 05b falla porque cambió el texto (se actualiza en I8; Maestro tarda ~8 s en asentarse con la vista previa, así que no puede tocar dentro de los 5 s). Pendientes de pulido: «LISTO (0)» deshabilitado en mayúsculas frente a «Listo (1)», y la X de cerrar pegada a la píldora de modo; el plugin no pasa el nombre del lote (EXTRA_BATCH_NAME listo para conectarlo).
- L13 I3 (cb59be5): Portada (conteos reales, aviso local, «Elegir lote y escanear documento»), Lotes (miniaturas de 56 px con iniciales, fecha completa, plurales, contador 0/100, menú en hoja con renombrar y borrar solo si está vacío), Lote (aviso de modelo faltante → Gestionar modelos, chips Revisada/Sin revisar, barra de captura fija con «Exportar este lote»). vitest 1033, svelte-check 0, E2E 01/02/03/04/05/06/11/12 pasan; 05b falla por el texto nuevo de la cámara (I8). Desvíos: se mantienen los subtítulos de captura actuales, sin chip «Corregida» ni de hablantes (no hay dato en la lista). Para I8: con navegación por gestos la manija del sistema se dibuja sobre «Exportar este lote» (falta el margen inferior del sistema en la WebView).
