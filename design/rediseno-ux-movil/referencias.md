# Análisis de referencias Android (diciembre 2026)

Entregable 3. Investigación web con fuentes. Lo marcado **[sin verificar]** no se pudo confirmar en una fuente.

## 1. Material Design 3 y M3 Expressive: qué adoptar

M3 Expressive (mayo 2025) mantiene los componentes de M3 pero agrega variantes más grandes y redondeadas y movimiento por resortes. Las curvas y duraciones clásicas quedan solo para transiciones ([easing y duración](https://m3.material.io/styles/motion/easing-and-duration/tokens-specs), [movimiento Expressive](https://m3.material.io/blog/m3-expressive-motion-theming)).

| Tema | Valor | Fuente |
|---|---|---|
| Navegación | Barra inferior en teléfonos (<600 dp), 3 a 5 destinos fijos; riel desde 600 dp | [Navigation bar](https://m3.material.io/components/navigation-bar), [clases de ventana](https://developer.android.com/develop/adaptive-apps/guides/use-window-size-classes) |
| Alto de la barra | 80 dp (M3), 64 dp (Expressive); indicador activo 64/56 dp | [BottomNavigation.md](https://github.com/material-components/material-components-android/blob/master/docs/components/BottomNavigation.md?plain=1) |
| FAB | FAB, FAB mediano y grande; el chico ya no se recomienda. FAB extendido chico/mediano/grande | [FAB](https://m3.material.io/components/floating-action-button/specs), [FAB extendido](https://m3.material.io/components/extended-fab/specs) |
| Barra de herramientas | Acoplada: ancho completo, 64 dp, controles de 48 dp; **no combinar una barra acoplada con la barra de navegación abajo**; la flotante sí | [Toolbars](https://m3.material.io/components/toolbars/specs) |
| Hojas inferiores | Modal (con velo) o estándar (no bloquea) | [Bottom sheets](https://m3.material.io/components/bottom-sheets) |
| Formas | 0 / 4 / 8 / 12 / 16 / 28 dp / completa | [Shape](https://m3.material.io/styles/shape/corner-radius-scale) |
| Movimiento | `emphasized cubic-bezier(0.2,0,0,1)`, `decelerate (0.05,0.7,0.1,1)`, `accelerate (0.3,0,0.8,0.15)`; 200 ms cortas, 550 ms largas; resortes en componentes | [tokens](https://github.com/material-components/material-web/blob/main/tokens/versions/v0_192/_md-sys-motion.scss) |
| Zona táctil | ≥ 48 × 48 dp | [Touch target](https://support.google.com/accessibility/android/answer/7101858?hl=en) |
| Contraste | Texto 4,5:1 (grande 3:1); íconos 3:1; texto ≥ 12 sp; nunca solo color | [Accesibilidad visual](https://developer.android.com/design/ui/mobile/guides/foundations/accessibility) |
| Háptica | Escasa y con significado; `performHapticFeedback()` estándar, sin permiso VIBRATE | [Principios](https://developer.android.com/develop/ui/views/haptics/haptics-principles) |
| Atrás predictivo | Vista previa del destino al deslizar; animaciones del sistema en Android 15+ | [Predictive back](https://developer.android.com/design/ui/mobile/guides/patterns/predictive-back) |
| De borde a borde | Obligatorio desde Android 15: el contenido va detrás de las barras y respeta sus márgenes | [Insets](https://developer.android.com/develop/ui/compose/system/insets) |
| Color dinámico | Paletas tonales accesibles, pero los componentes propios deben usar los roles correctos | [M3 en Compose](https://developer.android.com/develop/ui/compose/designsystems/material3) |

**Para EntropIA:** barra inferior (como mucho 5 destinos), una sola entrada de captura clara, hojas inferiores para acciones contextuales, márgenes del sistema respetados en todas las pantallas, atrás predictivo coherente.

## 2. Apps de referencia: qué tomar y qué evitar

### Captura de documentos
- **Escáner de Google Drive.** Tomar: contorno de la hoja en vivo con modo Auto/Manual; tira de páginas tras capturar (agregar, volver a sacar, borrar, recortar, girar, filtro); nombre sugerido; limpieza automática ([ayuda](https://support.google.com/drive/answer/3145835)). Evitar: suponer la nube como destino.
- **Google Lens.** Tomar: acciones directas sobre el texto reconocido (copiar, buscar) como modelo para el OCR ([Play](https://play.google.com/store/apps/details?id=com.google.ar.lens)). Lección de su rediseño 2025: **una entrada de captura clara, no tres** ([Android Police](https://www.androidpolice.com/new-google-lens-ui-refresh/)).
- **Adobe Scan.** Tomar: detección y corrección automáticas con ajuste posterior; texto buscable. Evitar: atadura a la nube y ventas forzadas.
- **Genius Scan.** Tomar: proceso en el teléfono, etiquetas, búsqueda, renombrado inteligente, exportación flexible ([Play](https://play.google.com/store/apps/details?id=com.thegrizzlylabs.geniusscan.free)). Evitar: OCR detrás de una suscripción.
- **Microsoft Lens: retirada** (fuera de las tiendas el 9/2/2026, sin escaneo nuevo desde el 9/3/2026; [Microsoft](https://support.microsoft.com/en-us/lens/retirement-of-microsoft-lens)). Su reemplazo en OneDrive no guarda escaneos en el teléfono ([Windows Central](https://www.windowscentral.com/software-apps/microsoft-lens-is-dead-microsoft-wants-you-on-onedrive-but-it-doesnt-let-you-save-scans-locally)): trabajar sin nube es el diferencial de EntropIA.

### Audio y transcripción
- **Grabadora de Google (Pixel).** Tomar: «Hablante 1/2» automáticos, transcripción guardada y compartible, búsqueda dentro de la grabación, tocar una palabra para saltar al audio ([hablantes](https://support.google.com/pixelphone/answer/16269004), [transcripciones](https://support.google.com/pixelphone/answer/16267698)). Le falta lo que EntropIA sí necesita: español primero, consentimiento y marcas.
- **Otter.ai.** Tomar: lectura con búsqueda y marcas. Evitar: nube, límites de plan.
- **Easy Voice Recorder.** Tomar: abrir → botón grande de grabar → lista y reproducción, sin configurar nada ([Play](https://play.google.com/store/apps/details?id=com.coffeebeanventures.easyvoicerecorder)). (Just Press Record es solo de Apple.)

### Fotos y edición
- **Google Fotos.** Tomar: grilla agrupada, selección múltiple con barra contextual abajo, editor con recorte y giro por gestos ([organizar](https://support.google.com/photos/answer/14169846), [editar](https://support.google.com/photos/answer/6128850)).
- **Snapseed.** Tomar: deslizar vertical elige el ajuste y horizontal lo cambia, con la vista siempre en la imagen ([Tune Image](https://support.google.com/snapseed/answer/3111600)). Evitar: ocultar el control activo.
- **Lightroom Mobile.** Tomar: reglas con valor visible y doble toque para restablecer ([gestos](https://helpx.adobe.com/lightroom/mobile/get-started/gesture-controls-in-lightroom-for-mobile.html)). Evitar: paneles que comen alto de pantalla.

### Captura y organización
- **Things 3, Todoist, TickTick.** Tomar: captura en ≤ 2 toques, entrada rápida con valores por defecto, accesos desde el escritorio del teléfono ([Things](https://culturedcode.com/things/support/articles/2249437/), [Todoist](https://play.google.com/store/apps/details?id=com.todoist)). Evitar: bandeja de entrada que deja ítems sin datos; EntropIA debe asignar el lote al guardar.
- **Notion y Obsidian.** Tomar: estructura navegable (Notion) con archivos locales (Obsidian) ([Notion](https://www.notion.com/help/notion-for-mobile), [Obsidian](https://obsidian.md/help/android)).
- **Arc Search** (advertencia: discontinuada). Lección: distinto no es críptico; no esconder la navegación ([Arc](https://resources.arc.net/hc/en-us/articles/25482329571479-Arc-for-iOS-Android-Arc-Search)).
- **Nothing.** Tomar: monocromo + un acento + tipografía como identidad, con contención. Evitar: abusar del estilo matriz de puntos, que daña la lectura ([Pocket-lint](https://www.pocket-lint.com/apps-that-feel-right-at-home-on-my-nothing-phone-3/)).

### Trabajo de campo y lectura
- **KoboCollect/ODK, Survey123, iNaturalist.** Tomar: todo sin conexión y «enviar cuando haya red»; formularios en secciones cortas; GPS y fotos dentro del formulario; modos Simple y Avanzado ([Kobo](https://docs.kobolabs.dev/data_collection_kobocollect.html), [Survey123](https://doc.esri.com/en/arcgis-survey123/latest/capture/main/capture-data-overview.html), [modos iNaturalist](https://help.inaturalist.org/en/support/solutions/articles/151000211878)). Evitar el error clásico de iNaturalist en Android: un tilde gris chico arriba a la derecha para guardar; los usuarios no encontraban cómo guardar ([foro](https://forum.inaturalist.org/t/make-the-save-button-on-android-more-obvious/6209)). Mejor: botón grande abajo, «Guardar y agregar otro».
- **Kindle.** Tomar: lectura cómoda y lectura y audio sincronizados (modelo para la transcripción con el audio).

## 3. Catálogo de patrones aplicado a EntropIA

Reglas generales: permisos **en contexto**, nunca al abrir; explicar para qué; «Ahora no»; la app sigue usable si se niega ([permisos](https://developer.android.com/training/permissions/usage-notes)). Trabajos largos con notificación en primer plano ([trabajo largo](https://developer.android.com/develop/background-work/background-tasks/persistent/how-to/long-running)). **Snackbar con Deshacer** para lo reversible; diálogo solo para lo irreversible ([Snackbar](https://m3.material.io/components/snackbar/overview)).

| Patrón | Dónde en EntropIA |
|---|---|
| Acción principal abajo, al alcance del pulgar (48 dp) | Inicio: «Capturar» abre Documento / Foto / Entrevista. Lote: barra flotante. Editor: barra de herramientas abajo. Cámara: disparador grande abajo. Grabadora: Grabar/Pausa/Marca abajo. Ficha: «Guardar» abajo |
| Captura primero | Un toque para capturar; el lote se elige al guardar o es el último usado |
| Revelado progresivo | Ficha: obligatorios arriba (título, fecha, lugar), el resto plegado. Editor: básico (recorte, giro, filtro) → avanzado (perspectiva, enderezado). Modelos: lo esencial a la vista, lo técnico oculto |
| Edición en el lugar y barra contextual al seleccionar | Lote: mantener apretado → Mover, Reconocer texto, Borrar. Transcripción: tocar un tramo para saltar al audio, renombrar hablantes |
| Deslizar + Deshacer en vez de confirmar | Borrar página, foto, marca o ítem → snackbar «Deshacer» |
| Estados vacíos útiles | «Todavía no hay lotes — funciona sin internet» con las dos acciones; «Sin modelos — bajá el de español para transcribir sin internet» |
| Trabajos largos | OCR, corrección automática y transcripción con progreso en línea y notificación; exportación con «Abrir / Compartir» al terminar |
| Permisos en contexto | Cámara al tocar Documento/Foto; micrófono al tocar Entrevista con «el audio no sale del teléfono»; ubicación al agregar el lugar |
| Atrás predictivo y de borde a borde | Grabación: atrás no la corta (sigue en la notificación). Formulario con cambios: borrador guardado y aviso |

## 4. Identidad propia sin aspecto de plantilla

- **Tipografía como identidad:** serif de presentación para títulos de lotes y una sans para la interfaz; números tabulares para tiempos y coordenadas.
- **Libreta de campo editorial:** superficies con tono de papel, filetes, sellos tipo «LOTE 04 · 12 ítems», monoespaciada para identificadores.
- **Táctil contenido:** sombras suaves en las miniaturas, disparador con recorrido y vibración estándar.
- **Monocromo + un acento:** casi negro o crema con un solo color para Grabar y la acción principal; color dinámico como opción, no por defecto.
- **Evitar:** navegación escondida, abuso de efectos que dañan la lectura, y el violeta M3 por defecto con Roboto, que delata plantilla.

## Sin verificar
Alto por defecto de las hojas inferiores, tamaños exactos de íconos del FAB y números de los resortes de M3 Expressive (las páginas de m3.material.io no se pudieron leer); costo real de un mosaico de Ajustes rápidos.
