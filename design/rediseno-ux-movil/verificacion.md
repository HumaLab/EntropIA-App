# Verificación de Prototipos UI/UX — EntropIA Móvil (01–07)

**Alcance:** Verificación automatizada (Google Chrome headless + CDP sobre `file://`, viewports 360×780 y 412×780 dp, tema claro/oscuro, navegación por gestos y 3 botones, estados forzados, `prefers-reduced-motion: reduce`), auditoría estática del DOM/JS de cada archivo autocontenido y revisión visual de capturas del lienzo telefónico guardadas en `/tmp/uxverify/01/`…`/tmp/uxverify/07/`.  
**Fuentes de verdad:** `brief.md` (13 requisitos) y `auditoria/inventario.md` (cobertura completa). Ningún archivo en `/home/agustin/OpenCode/EntropIA-App` fue modificado.

---

## Resumen transversal de controles verificados

- **Sintaxis JS (`new Function`):** Los 7 archivos compilan sin errores de sintaxis.
- **URLs externas / red:** **0 peticiones de red externas** en los 7 prototipos (`net: []`). Ningún `src`, `href` ni `url()` apunta a recursos remotos (solo `xmlns="http://www.w3.org/2000/svg"` en P2/P6 y el texto visible `https://entropia…/privacidad` en P4).
- **`prefers-reduced-motion: reduce`:** **Aprobado en los 7 prototipos** — emulando `reduce`, todas las animaciones CSS/WAAPI y transiciones activas dentro del teléfono bajan a `0` (`anim: 0, infinite: 0, trans: 0, running: 0`).
- **Dimensiones del lienzo telefónico:** P1, P2, P4, P5 y P6 miden exactamente `360×780` y `412×780`; P7 mide `360×782` / `412×782` (+2 px por borde); P3 mide `360×804` / `412×804` (+24 px sobre el brief).
- **Capturas de pantalla:** Todas las pantallas clave (portada claro/oscuro, 412+3 botones, lotes, lote, documento, editor, visor, cámara con borrado armado, entrevista grabando, transcripción con hablantes, ficha, mover, exportar, ajustes, modelos, vacío, error y permiso denegado) fueron guardadas en `/tmp/uxverify/01/` a `/tmp/uxverify/07/` (34 a 56 PNG por prototipo; 40 PNG en `07/`).

---

## Evaluación por prototipo

### P1 · `01-libreta-de-campo.html` (Libreta de campo — editorial)

- **Errores de consola / excepciones:** **CRÍTICO (55 excepciones en el crawl).** En la línea 787–788:
  ```js
  const go=ev.target.closest("[data-go]");
  if(go){ buzz(10); pulse(go); go(go.dataset.go); return; }
  ```
  La variable local `const go` oculta (*shadows*) la función global `go(route)`. En consecuencia, **toda navegación dentro del teléfono lanza `TypeError: go is not a function`**: tabs inferiores (`Cuaderno`, `Lotes`, `Ajustes`), tarjetas de ítems/lotes, hoja `Capturar` (`Documento`/`Foto`/`Entrevista`), `Ver en grande`, `Editar página`, `Volver a sacar`, `Listo` de cámara, `Empezar`/`Detener` entrevista, `Borrar` ítem y `Inicio` del sistema. Solo funciona navegar mediante el `<select id="goto">` del panel externo y `back()`.
- **Navegación y modos:** Claro/oscuro, gestos/3 botones (con SVG propios) y 360/412 dp funcionan. El gesto de borde (`pointerdown`/`pointerup`, línea 847) compara `x0 < 28` en coordenadas de ventana (`clientX`) en vez de relativas al teléfono, por lo que falla cuando el teléfono tiene margen izquierdo > 28 px.
- **Cobertura (42 funciones):** `✓ 23` · `◐ 18` · `✗ 1` *(10 de los `◐` existen en código/DOM pero chocan con `go is not a function` al hacer clic; sin ese bug P1 tendría ~33 `✓`)*.
- **Falsos positivos en su tabla «Cobertura»:**
  - Afirma *«Navegación inferior + Capturar + atrás»*: la navegación interna está rota por el shadowing de `go`.
  - Afirma *«Editor (recorte/persp/enderezar/giro/filtros/aplanar/restablecer)»*: falta **Aplanar**.
  - Afirma *«Exportar (PC zip + paquete + acuse)»*: no muestra tabla de ítems excluidos con motivo ni input de validación de acuse 8-hex ni paquetes anteriores/borrado armado.
  - Afirma *«Modelos (instalar/actualizar/borrar/espacio)»*: falta **Instalar desde archivo**; `Actualizar` es `noop` («Demo: sin efecto»).
  - Afirma *«Permisos (cámara/micro/GPS)»*: solo implementa pantalla de permiso de **cámara**; faltan micrófono y ubicación denegados.
  - Afirma *«Ajustes (9 secciones) + idioma + licencias + privacidad»*: falta **recorte prudente/decidido** (tiene `Equilibrada/Fina` con `noop`), y las licencias no tienen URL ni botón Abrir de privacidad.
- **Hallazgos de calidad:**
  - **[ALTA]** Navegación interna completamente rota (`TypeError: go is not a function`, línea 788).
  - **[ALTA]** Contraste oscuro fallido: botón `Detener` en `ent-grab` usa texto `#ffffff` sobre `#e88a8a` (**2.49:1**, exige ≥ 4.5:1).
  - **[ALTA]** Contenido oculto detrás de la barra inferior (`actionbar` Mover/Borrar + `tabbar`): en `documento`, `foto` y `ent-det`, al scrollear al fondo quedan **+81 px** tapados (campos finales de ficha ocultos tras la barra fija tanto en gestos como en 3 botones).
  - **[MEDIA]** 30 objetivos táctiles únicos `< 48 dp` a 360 dp: `div.track` de reproducción (`282×6 px`), `span` «Renombrar hablante» (`56×15 px`), 5 switches (`56×36 px`), botones `Guardar` / `Subir` / `Bajar` (`44 px` de alto).
  - **[MEDIA]** 90 ocurrencias (13 estilos) de texto `< 12 px`: `CAPTURAR` en el FAB a **8.5 px**, badges de duración `48:12` a **10 px**, etiquetas/botones de grabación (`Pausar`, `Marcar`, `Detener`) y pies a **11 px**.
  - **[MEDIA]** En `camera-armed-delete.png`, las miniaturas de páginas se superponen sobre el texto de destino (`va al lote ...`). En `home-light.png`, el FAB circular central tapa parcialmente el ítem inferior.
  - **[BAJA]** 6 textos con filtración de demo en la UI del teléfono (`Demo: sin efecto en el prototipo.`, `Página 2 de 5 (demo).`, `Saltaste a 14:27 (demo).`, `Ajustes del sistema (simulado).`).
  - **[OK]** 0 glifos/emojis usados como íconos (set SVG coherente, incluyendo 3 botones), 0 desbordes horizontales a 360 dp, 10/10 contrastes declarados en ficha coinciden exactamente con el cálculo WCAG.
- **Fortalezas:** Identidad editorial sobresaliente y genuinamente distinta (marfil/tinta/oxblood/noche cálida), manijas de recorte realmente arrastrables (`pointermove`), set SVG limpio sin emojis, contrastes declarados verificados al centésimo, deshacer consistente.
- **Veredicto:** Propuesta visual y conceptualmente de primer nivel, pero **inoperable por un bug trivial de 1 línea** (`const go` en línea 787) más un problema real de padding inferior (+81 px ocultos en fichas) y micro-tipografía (8.5–11 px). Con esos 3 arreglos pelearía el #1.

---

### P2 · `02-captura-primero.html` (Captura primero — camera-native)

- **Errores de consola / excepciones:** **0 errores** en carga, crawl completo (69 elementos) y cambios de estado/tema/ancho.
- **Navegación y modos:** Claro/oscuro (hoja clara intencional sobre hub OLED), 360/412 dp y botón `Atrás` en 3 botones funcionan. El gesto de borde no navegó hacia atrás en la prueba de arrastre con mouse.
- **Cobertura (42 funciones):** `✓ 8` · `◐ 20` · `✗ 14` — **la cobertura funcional más baja de los 7 prototipos**.
- **Falsos positivos en su tabla «Cobertura»:**
  - Afirma *«Lotes, crear/renombrar/borrar → hoja Archivo + lote»*: **no existen** renombrar lote ni borrar lote (ni el bloqueo con ítems); crear lote carece de validación de longitud/vacío visible.
  - Afirma *«Documento: páginas, subir/bajar, re-sacar, corregir, OCR, borrar 2 taps, última protegida»*: **no existen** editor de página (recorte, perspectiva, enderezar, girar, filtros, aplanar, restablecer = 0 ocurrencias en todo el HTML/JS), **no existe** visor de foto/zoom, **no existen** subir/bajar páginas ni copiar/volver a reconocer OCR.
  - Afirma *«Entrevista: previa/consentimiento, REC/pausa/marcas, detenida, player propio, transcripción+hablantes»*: faltan pausa/reanudar reales, marcas interactivas, interrupción por llamada, micrófono/BT, copia externa/nube, marcar consentimiento en detenida y editar/volver/borrar transcripción.
  - Afirma *«Ajustes (9 tarjetas)»* y *«Modelos (9–12)»*: faltan corrección automática separada docs/fotos, OCR automático, recorte prudente/decidido, licencias con URL/hash y privacidad con URL/Abrir (solo 1 párrafo genérico), instalar modelo desde archivo y catálogo de 9 modelos.
- **Hallazgos de calidad:**
  - **[ALTA]** Omisión de **14 funciones nucleares del inventario** (sin editor táctil de páginas, sin visor/zoom, sin renombrar/borrar lote, sin gestión real de transcripción ni modelos).
  - **[ALTA]** En el hub de cámara, el botón de **eliminar última captura** (`.thumb-del`, sobre la miniatura) mide **`32×32 px`** (`< 48 dp`), justo en el control que el usuario pidió cuidar especialmente.
  - **[MEDIA]** Uso de **11 tipos de glifos de texto como íconos** dentro del teléfono: `▤`, `▾`, `●`, `✓`, `↑`, `›`, `→`, `＋`, `−`, `▶` y `◁ ○ □` en la barra de 3 botones.
  - **[MEDIA]** 64 ocurrencias (3 estilos) de texto `< 12 px` (`11 px` en status bar, contador de miniaturas y `ÚLTIMAS 3 CAPTURAS — DESLIZÁ ↑ PARA VER TODO`).
  - **[MEDIA]** 2 ratios de contraste declarados levemente sobreestimados: señal `#FF4D00`/`#000000` (declara `6.4`, real `6.31`) y gris hoja `#5B5E63`/`#FFFFFF` (declara `7.0`, real `6.51`) — ambos siguen pasando AA.
  - **[BAJA]** 1 filtración de texto de diseño dentro del teléfono: `Reproductor propio · 48 dp · tocá un tramo para saltar`. En `s-ajustes`, un `<select>` resulta parcialmente ocluido (`occlMax: 1`). En `camera-armed-delete.png`, el snackbar cubre la base de la tira de revisión.
  - **[OK]** **0 fallos de contraste AA** en claro y oscuro, **0 desbordes horizontales** a 360 dp, **0 contenido oculto tras barras del sistema**, 0 excepciones JS.
- **Fortalezas:** Propuesta visual muy nítida y diferenciada (hub cámara OLED + hoja de archivo blanca arrastrable), contraste limpio (0 fallos AA), cero errores de ejecución, acceso ultrarrápido a captura.
- **Veredicto:** Excelente concepto visual de cámara-primero y código estable sin errores, pero **inaceptablemente incompleto** (pierde 14 funciones obligatorias del inventario, incluyendo todo el editor y el visor).

---

### P3 · `03-tierra-expresiva.html` (Tierra expresiva — M3 Expressive)

- **Errores de consola / excepciones:** **0 excepciones JS** en los 203 elementos clicados. Registra advertencia de consola `Blocked call to navigator.vibrate` al cargar sin gesto previo del usuario.
- **Navegación y modos:** Claro/oscuro, 360/412 dp, bottom nav 4 destinos + FAB extendido «Capturar», multiselección con *long-press*, y botón `Atrás` de 3 botones funcionan. El gesto de borde tiene el mismo error de coordenadas (`sx < 28` en `clientX` de ventana).
- **Cobertura (42 funciones):** `✓ 22` · `◐ 18` · `✗ 2` — segunda mayor cobertura interactiva real (junto con P1/P4), con búsqueda global viva, multiselección con barra contextual, OCR por lote con progreso/cancelar y validación real de acuse 8-hex (`^[0-9a-fA-F]{8}$`).
- **Falsos positivos en su tabla «Cobertura»:**
  - Afirma *«Lotes: crear/renombrar/borrar-bloqueado»*: **no existe botón ni flujo de renombrar lote**; borrar lote es solo un banner informativo estático (`Solo se puede borrar un lote vacío`).
  - Afirma *«Editor (básico + nivel 2, restablecer)»*: **ninguno de los controles del editor tiene listener JS** (`Recorte`, `Perspectiva`, `Girar izq./der.`, `Filtros`, `Enderezar`, `Restablecer` no hacen nada al clic). Falta **Aplanar**.
  - Afirma *«Modelos como almacenamiento»*: los botones `Instalar desde archivo`, `Borrar`, `Descargar lo que falta` y `Cancelar` en `s-modelos` están **sin cablear** (`NO CHANGE`).
  - Afirma *«sin emojis de acción»*: `s-buscar` utiliza **emojis a color** (`📄`, `🎙️`, `🖼️`) como avatares de tipo de ítem.
  - Afirma *«Entrevista: … bloqueada/denegada»*: faltan interrupción por llamada + continuar; en `s-entrevista`, `Marcar consentimiento aquí`, `Copiar`, `Editar`, `Buscar en texto` y `Borrar` no tienen listeners.
- **Hallazgos de calidad:**
  - **[ALTA]** **Emojis a color dentro del teléfono** (`📄`, `🎙️`, `🖼️` en `s-buscar`, visibles en `03/search-dark.png`) más glifos de texto (`✓`, `●`, `‹`, `›`, `→`, `▰` y `◀ ● ■` en 3 botones). Incumple directamente el requisito 7 del brief.
  - **[ALTA]** **Fallos severos de contraste AA** en ambos temas:
    - Oscuro (`search-dark.png`): títulos de búsqueda en **`#000000` sobre `#251c12` (1.25:1 — ilegible)**; `Manijas de recorte` en `s-editor` `#2a1608`/`#251c12` (**1.03:1**); botón `Borrar` `#ffffff`/`#f08a8a` (**2.41:1**).
    - Claro: `s-camara` texto `#6c4a2a` sobre `#0d0a07` (**2.49:1**); `s-lotes` punto `#8a7660`/`#fffdf6` (**4.26:1**). *(Los ratios principales de su ficha sí coinciden exactamente con WCAG, pero esos elementos concretos no heredan los tokens de tema.)*
  - **[ALTA]** **Barra de gestos mal posicionada y oclusión masiva:** la píldora de gestos aparece **arriba de la bottom nav** en vez del borde inferior del teléfono (`home-light.png`). Además, el `topbar` sticky tapa los primeros elementos en 6–7 pantallas (`HID TOP -25 a -220 px`) y en modo 3 botones el FAB `Capturar` tapa el botón `Recientes`. En `camera-armed-delete.png`, la píldora armada aplasta el obturador a un óvalo vertical, corta el texto `5 s`, el snackbar tapa los controles y la bottom nav permanece visible dentro de la cámara.
  - **[MEDIA]** Lienzo mide `360×804` en lugar de `360×780`. 5 objetivos `< 48 dp` (switches `56×36 px`, link `#wjump` `110×18 px`). 22 ocurrencias de texto `< 12 px` (`11 px` en chips `.badge`). Desborde/recorte en `s-entrevista` (`input` `sw=292 cw=240`) y scroll horizontal en chips de `s-lote`.
  - **[MEDIA]** Filtraciones de diseño dentro del teléfono: `(Lightroom)` en `s-editor` y `Se muestra el nombre (D05)` al abrir el diálogo de borrado (`askDel`, línea 449).
- **Fortalezas:** Arquitectura muy completa y rica (búsqueda global real, multiselección con *long-press*, 3 tabs por ítem, paleta terracota/arena cálida y memorable en claro, validación real de acuse 8-hex y creación de lote, 100 % de tokens declarados exactos).
- **Veredicto:** Gran arquitectura de información e identidad en modo claro, pero **gravemente perjudicado por defectos visuales/técnicos sin pulir** (emojis en búsqueda, texto negro sobre fondo oscuro 1.25:1, cámara deformada, barra de gestos encima de la navegación y botones de editor/modelos sin lógica).

---

### P4 · `04-una-mano.html` (Una mano — reachability + gestos)

- **Errores de consola / excepciones:** **1 excepción JS crítica.** Al pulsar `Generar zip para la PC` en `exportar` (línea 641): `TypeError: Cannot set properties of null (setting 'textContent')` porque busca `#exportar .calm h1` (inexistente), rompiendo el paso 2→3 del flujo de exportación. Además, `entrevista-pausa` no se activa correctamente desde el panel (`mismatch: want entrevista-pausa, got modelos`).
- **Navegación y modos:** **Único prototipo donde tanto el gesto de borde (`edgeSwipe: lote->lotes`) como el botón `Atrás` de 3 botones funcionaron de inmediato.** Claro/oscuro y 360/412 dp operan correctamente.
- **Cobertura (42 funciones):** `✓ 25` · `◐ 14` · `✗ 3` — **mayor cantidad de funciones verificadamente interactivas (`✓ 25`)**, incluyendo hojas arrastrables con *detents*, renombrar/borrar lote, editor N1+N2, cámara con ráfaga y 5 s, mover, borrar con nombre y deshacer.
- **Falsos positivos en su tabla «Cobertura»:**
  - Afirma *«Exportar resumen/tablas/PC zip/paquete/acuse/bulk»*: **crashea** al generar ZIP para PC (línea 641) y no tiene lista de excluidos con motivo ni borrado masivo.
  - Afirma *«Ficha 8+ campos + confirmar»*: la hoja `sheet-ficha` omite campos clave (sin `Procedencia`, sin `Participantes` de entrevista, sin botón `Confirmar` de «De la captura · revisar»).
  - Afirma *«Entrevista previa/grabando/pausa/marcas/detenida/bloqueada/denegada»*: faltan micrófono/BT, copia externa/nube, interrupción por llamada, marcar consentimiento en detenida, transcripción vacía/error modelos y progreso/cancelar real.
  - Afirma *«Ajustes 9 tarjetas»*: reemplaza `Clásica/Inteligente/Avanzada` por `Rápido/Equilibrado/Detallado`, falta corrección automática separada docs/fotos y recorte prudente/decidido.
  - Afirma *«set propio (nunca emoji)»*: usa el **emoji `🖼` (`U+1F5BC`)** dentro de una tarjeta en el teléfono.
- **Hallazgos de calidad:**
  - **[ALTA]** **20 filtraciones de anotaciones de diseño dentro de la UI del teléfono** (el peor de los 7): códigos `(D01)`, `(D02)`, `(D05)`, `(D07)`, `(D08)`, `(D09)`, `(D13)`, `(D14)`, `(D15)`, `(D17)`, `(D18)`, `(D19)`, `(D20)`, `(D23)`, `(D25)`, `(D36)`, `(D37)`, `(D39)`, `(D40)` visibles en casi todas las pantallas, más un pie fijo dentro del teléfono explicando *«Atrás del sistema simulado…»* (`home-light.png`).
  - **[ALTA]** **Excepción JS que rompe Exportar** (`TypeError` en línea 641).
  - **[ALTA]** **Fallo de contraste en modo oscuro:** enlaces `0:42 saltar` / `3:10 saltar` en `entrevista-stop` heredan el azul por defecto del navegador (`#0000ee`) sobre `#101828` (**1.89:1**). Además, sobreestima levemente cobalto/blanco (`5.9` vs real `5.13`) y cobalto oscuro (`6.4` vs real `5.82`).
  - **[MEDIA]** Emoji `🖼` (`U+1F5BC`) + glifos (`▰`, `←`, `→`, `✓`, `●`, `○`) + barra de 3 botones con glifos `◀ ● ■` de **`88×40 px`** (`< 48 dp` y sin `aria-label`). Otros objetivos `< 48 dp`: link `Gestionar modelos` (`202×15 px`), links `saltar` (`75×19 px`), switches (`56×40 px`).
  - **[MEDIA]** En `camera-armed-delete.png`, el toast `¿Eliminar la última?` tapa el obturador y la guía muestra el typo literal `tira: [1] [2] air`. Recorte leve en chip `Cámara · documento` (`sw=159 cw=156`).
  - **[OK]** **0 textos `< 12 px`**, **0 contenido oculto detrás de barras del sistema (`hidden=0, occlMax=0`)**, único con gesto de borde funcional out-of-the-box.
- **Fortalezas:** Ergonomía excepcional para una mano (*command bar* inferior + zona superior de calma + cero oclusiones), cero textos `< 12 px`, gesto atrás predictivo realmente funcional, muy alta interactividad real (`✓ 25`).
- **Veredicto:** Base ergonómica y de interacción muy sólida, pero **contaminada por 20 textos de diseño `(D##)` dentro de la interfaz** (parece un wireframe anotado en vez de app final), un bug fatal en Exportar y enlaces azules por defecto en oscuro.

---

### P5 · `05-flujo-guiado.html` (Flujo guiado — pipeline de 4 etapas)

- **Errores de consola / excepciones:** **1 excepción JS crítica.** Al pulsar `Bajar ahora` en `s-modelos` (líneas 490 y 493): `fakeProg("#modprog", null, ...)` intenta `m.classList.remove("hidden")` con `m = null` → `TypeError: Cannot read properties of null (reading 'classList')`. También emite `Blocked call to navigator.vibrate` al cargar.
- **Navegación y modos:** Claro/oscuro y 360/412 dp funcionan. **En modo 3 botones, la navegación del sistema está completamente rota:** `t-nav` inyecta `<button>◁</button><button>○</button><button>□</button>` **sin listeners** (`3btnBack: s-lote->s-lote`) y además queda **tapada por la barra inferior `Hoy / Lotes / Ajustes`** (`occlMax: 42`, visible en `home-412-3btn-dark.png`). Tampoco implementa gesto de borde atrás.
- **Cobertura (42 funciones):** `✓ 17` · `◐ 21` · `✗ 4`.
- **Falsos positivos en su tabla «Cobertura»:**
  - Afirma *«Lotes: crear/renombrar/borrar»*: **no existen** renombrar lote ni borrar lote (ni bloqueo con ítems).
  - Afirma *«Documento: páginas, subir/bajar, re-sacar, corregir, OCR, borrar, mover, visor, editor»*: no existen **subir/bajar páginas** ni **volver a reconocer OCR**; los botones del editor (`Recorte`, `Girar`, `Filtro B/N`, `Aplicar y seguir`) no tienen efecto en DOM (`NO CHANGE`); falta `Aplanar` y `Restablecer` 2 pasos.
  - Afirma *«Modelos: instalar/archivo/borrar/espacio»*: `Bajar ahora` **crashea** con `TypeError`; `Instalar desde archivo` y `Borrar` no tienen listeners.
  - Afirma *«Entrevista 4 estados»*: falta interrupción por llamada, copia externa/nube, transcripción vacía/error modelos y participantes en ficha.
  - Afirma *«iconos propios (nunca emoji)»*: usa el **emoji `📍` (`U+1F4CD`)** en `<h3>📍 De la captura · revisar</h3>` y glifos `✕`, `⚑`, `✓`, `›`, `◁ ○ □`.
- **Hallazgos de calidad:**
  - **[ALTA]** **Contraste ilegible en modo oscuro:** en `batch-dark.png`, los 4 pasos del stepper (`1 · Capturar`, `2 · Revisar`, `3 · Describir`, `4 · Entregar`) renderizan texto negro `#000000` sobre verde oscuro `#16281f` (**1.36:1** y **1.39:1**). Además sobreestima levemente `tinta/fondo` (`14.2` vs real `13.32`) y `sec/fondo` (`5.1` vs real `4.80`).
  - **[ALTA]** **Colisión de capas con barras de navegación:** en `home-412-3btn-dark.png` la barra de 3 botones queda completamente oculta bajo la `bottomnav` (`occlMax=42`) y sin evento `click`; en `camera-armed-delete.png` la `bottomnav` corta por la mitad los botones inferiores de la cámara (`Cambiar a Foto` / `Listo`).
  - **[ALTA]** **Excepción JS en Modelos** (`TypeError` en `fakeProg` al pulsar `Bajar ahora`).
  - **[ALTA]** **Emoji `📍` y glifos de texto como íconos** (`✕` en cerrar cámara/visor, `⚑` en marcar momento, `›`, `✓`, `◁ ○ □`).
  - **[MEDIA]** 3 objetivos `< 48 dp` (switch `Idioma español` `56×32 px`, `<summary>` `290×38 px`, botón `Atrás` `45.9×48 px`). En `batch-dark.png` / `home-412-3btn-dark.png`, la hoja `Mover «Acta 1908»` queda abierta persistentemente al cambiar de pantalla si no se cierra.
  - **[BAJA]** 2 menciones de simulación (`imagen del acta (simulada)`, `aria-label="Cámara nativa simulada"`).
  - **[OK]** **0 textos `< 12 px`**, **0 desbordes horizontales**, **0 fallos de contraste en modo claro**.
- **Fortalezas:** Propuesta de IA muy clara y empática para usuarios no técnicos (flujo guiado en 4 etapas con anillo de progreso, ficha 1-pregunta + «Ver todo», «Marcar consentimiento aquí» presente, tema claro salvia/menta agradable y sin texto `< 12 px`).
- **Veredicto:** Muy buena idea de producto (flujo guiado), pero **requiere rehacer la capa oscura, el layout de cámara/3 botones, los glifos/emoji y el crash de Modelos**.

---

### P6 · `06-instrumento.html` (Instrumento — precisión para operarios expertos)

- **Errores de consola / excepciones:** **0 excepciones JS** en los 329 elementos clicados (solo aviso `Blocked call to navigator.vibrate` al cargar).
- **Navegación y modos:** Claro/oscuro, 360/412 dp, tabs de 5 destinos + barra de transporte persistente expandible (`OCR 12/50 · TRSC 34% · EXP LISTO`) funcionan con gran fluidez. **Sin embargo, el botón `Atrás` de 3 botones no tiene listener** (`3btnBack: s-lote->s-lote`), usa glifos `◁ ○ □`, y el gesto de borde solo escucha `touchstart` (no `pointer`), comprueba `sx < 24` en `clientX` y está hardcodeado a `show('s-lotes')` en vez de usar historial.
- **Cobertura (42 funciones):** `✓ 13` · `◐ 29` · `✗ 0` — **único prototipo con `0` funciones ausentes del inventario** (incluye interrupción por llamada, transcripción vacía/en curso/lista, tabla de excluidos con motivo, recorte prudente/decidido, participantes, multiselección batch y vúmetro/timecode). **Pero** el examen de su `<script>` y el crawl confirman que gran parte de sus botones secundarios son **cascarones sin listener JS** (`NO CHANGE`): `Renombrar`, `Recorte`/`Persp.`/`Ender.`/`Filtro`/`±90°`/`Aplanar`/`Restablecer` (solo los 4 sliders y `Aplicar` funcionan), `Anterior`/`Siguiente` del visor, `Copiar`/`Re-reconocer` OCR, `Cancelar`/`Copiar`/`Editar`/`Borrar` transcripción, `Compartir`/`Guardar`/`Confirmar` en Exportar, `Descargar`/`Borrar`/`Archivo`/`Actualizar` en Modelos, y `camTrashF` en la cámara de foto (solo la cámara de documento arma el borrado de 5 s).
- **Falsos positivos en su tabla «Cobertura»:**
  - Su tabla lista las 15 áreas como presentes — visualmente es la más completa (0 `✗`), pero **exagera su interactividad real** en Editor, Visor, OCR, Transcripción, Exportar, Ajustes (donde `Clásica/Inteligente/Avanzada` y `prudente/decidido` son texto estático, no controles) y Modelos.
  - En `s-perm-mic`, cámara y GPS denegados aparecen solo como una línea de texto en un banner dentro de la pantalla de micrófono.
- **Hallazgos de calidad:**
  - **[ALTA]** **Fallos de contraste AA en modo claro (4 pares) + cifra declarada falsa:** el ámbar `#b77900` sobre papel `#f4f2ec` rinde **`3.26:1`** (en su ficha declara **`4.6:1`**, sobreestimado en +1.34!), y sobre `#fbfaf6` / `#ffffff` rinde `3.50:1` y `3.65:1`. Afecta botones activos (`Recorte`, `C`), badges (`OCR 12/50`) y cabecera (`P6`). También sobreestima rojo claro (`5.8` vs `5.12`) y rojo oscuro (`6.9` vs `6.06`).
  - **[ALTA]** **504 ocurrencias (17 estilos) de texto `< 12 px`** — el peor incumplimiento del requisito 9 (`≥ 12 sp`): `-60` dB a **9 px**, `4000px` a **10 px**, y toda la interfaz de tablas, headers `<th>`, badges, fechas y etiquetas de la barra inferior a **11 px**.
  - **[ALTA]** **26 objetivos táctiles `< 48 dp`**, encabezados por **11 checkboxes de `24×24 px`** en tablas de `s-lotes`, `s-lote` y `s-doc` (y botón `+` de `34×48 px` en `s-ent-grab`).
  - **[MEDIA]** **Desborde horizontal a 360 dp** en 3 pantallas: `s-lotes` (`sw=370 cw=356`), `s-editor` (`sw=362 cw=356`) y `s-modelos` (`sw=381 cw=356`).
  - **[MEDIA]** **Contenido oculto tras barra fija:** en `s-doc`, el último campo (`textarea#fDes`) queda **+29 px** oculto tras la barra de transporte/tabs. Además, los `<svg>` dentro de chips `.bdg` (`REV`, `TXT` en `home-light.png` / `home-dark.png`) carecen de `viewBox="0 0 24 24"`, por lo que el ícono se recorta y se ve como un trazo roto.
  - **[MEDIA]** Barra de 3 botones usa glifos `◁ ○ □` y su botón `Atrás` no funciona; cámara de foto (`camTrashF`) no tiene handler de borrado armado.
  - **[BAJA]** 4 textos semi-técnicos/simulados en UI (`Llamada entrante simulada…`, `Densidad compacta: 44 dp/fila.`). Glifos tipográficos menores (`→`, `−`, `…`, `×`).
  - **[OK]** **0 fallos de contraste AA en modo oscuro**, 0 excepciones JS, cámara de documento con mejor borrado armado visual de los 7 (`06/camera-armed-delete.png`), 0 emojis.
- **Fortalezas:** Dirección estética impecable en modo oscuro (instrumento técnico/Leica), **único con 0 huecos de inventario** (incluye llamada entrante, transcripción vacía/3 fases, transporte en segundo plano con bandeja de trabajos, vúmetro con *peak-hold* y onda con marcadores, cámara con borrado armado ejemplar).
- **Veredicto:** El diseño más completo en alcance y el más memorable en modo oscuro para operarios expertos, pero necesita corregir **cuatro deudas claras**: tipografía `< 12 px` (504 casos), checkboxes `24×24`, ámbar claro (`3.26:1` vs `4.6:1` declarado) y cablear los botones estáticos + `Atrás` de 3 botones.

---

### P7 · `07-archivo-refinado.html` (Archivo nocturno refinado — S11, app actual mejorada)

- **Errores de consola / excepciones:** **0 excepciones JS** en los 136 elementos clicados (solo aviso `Blocked call to navigator.vibrate` al cargar).
- **Navegación y modos:** Claro/oscuro, 360/412 dp y **3 botones con SVG propios y `Atrás` funcional** (`s-lote->s-lotes`). El gesto de borde solo escucha `touchstart` (no mouse/pointer) y comprueba `tx0 < 28` en coordenadas `clientX` de ventana.
- **Cobertura (42 funciones):** `✓ 12` · `◐ 25` · `✗ 5`.
- **Falsos positivos en su tabla «Cobertura»:**
  - Afirma *«Lotes: crear, renombrar, borrado bloqueado»*: `Renombrar lote` solo dispara un toast (sin input); **no existe botón de borrar lote** (solo un hint `(D05)`).
  - Afirma *«Documento: páginas, ficha, mover, borrar»*: **no existen** subir/bajar páginas, borrar página (ni protección de última), borrar documento (solo `s-foto` tiene botón Borrar) ni corrección automática por página.
  - Afirma *«Editor (recorte, perspectiva+lupa, regla, giro, filtros)»*: manijas no arrastrables, regla solo `−5°…+5°` (inventario exige `−10°…+10°`), giro único (`Girar 90°`, no izq./der.), `Perspectiva` solo cambia `aria-pressed`, falta `Aplanar`, `Aplicar` y `Restablecer` en 2 pasos.
  - Afirma *«Transcripción: en curso/lista, hablantes, tocar=oir»*: **no existe** estado en curso/progreso/cancelar, **no existe** toggle separar hablantes ni editar/volver/borrar/vacía; tocar cualquier tramo siempre salta a `00:41`.
  - Afirma *«Ficha completa + GPS 'de la captura'»*: faltan inputs de `Procedencia`, `Idioma`, `Temas` (solo mencionados en el `<summary>`), falta `Participantes` en entrevista y falta botón `Confirmar`.
  - Afirma *«Exportar: zip PC, paquete, acuse»*: faltan lista de excluidos con motivo, `Compartir`/`Guardar`, input de confirmación 8-hex y lista/borrado de paquetes anteriores.
  - Afirma *«Ajustes completos + Avanzado»*: faltan 3 de 5 campos por defecto de ficha, autocorrección de fotos, **Clásica/Inteligente/Avanzada**, **recorte prudente/decidido**, **OCR automático**, URL/hash en licencias (dice *«copiá el código con un toque»* sin botón ni hash) y URL/Abrir de privacidad.
  - Afirma *«Modelos: instalar, desde archivo, borrar, espacio»*: solo lista 3 modelos (faltan 6 del catálogo) y `Instalar desde archivo`/`Borrar` son solo toasts; `Cámara` no tiene timeout de 5 s en la píldora armada; faltan `No consiente`, micrófono/BT, copia externa/nube, interrupción por llamada y permiso de ubicación denegado.
- **Hallazgos de calidad:**
  - **[ALTA]** **10 filtraciones explícitas de anotaciones de diseño `(D##)` dentro de la UI del teléfono** (p. ej. en portada: *«¿Por qué dos pasos? … (D01)»*, y en lotes, doc, foto, editor, entrevista, ajustes y modelos: `(D05)`, `(D13)`, `(D15)`, `(D16)`, `(D23)`, `(D35)`, `(D36)`, `(D39)`), más `una sola duración en toda la pantalla` en el reproductor y `(demo)` en botones del sistema.
  - **[ALTA]** **Fallo de contraste AA en cámara en modo claro (`07/camera-armed-delete.png`):** el badge `DOCUMENTO` / `FOTO` y el ícono del obturador renderizan `#0a0c12` sobre `#3d4a7d` (**2.30:1**, casi ilegible). Además, en su ficha declara `acento claro / fondo #f3f4f8 = 8.3:1` (real `7.72:1` sobre `#f3f4f8`; `8.49:1` es sobre `#ffffff`) y `apagado claro = 7.1:1` (real `6.76:1`).
  - **[MEDIA]** **4 recortes horizontales de texto (`clipped`) a 360 dp** en subtítulos de `s-lotes`, `s-doc`, `s-foto` y `s-ent-det` (`sw=171..240` vs `cw=160..206`).
  - **[MEDIA]** **Oclusión menor:** en `s-ajustes` (gestos), el último `<select id="advProc">` sobresale `+20 px` abajo y el switch `Enderezar documentos solo` queda tras el `topbar` sticky al scrollear; en `07/editor.png`, `LUPA ×4` tapa la manija superior derecha y `Arrastrá las manijas` tapa la inferior izquierda.
  - **[BAJA]** Solo **4 objetivos `< 48 dp`** (`Ver modelos` `105×40 px`, 3 chips de filtro `76×42 px`) y solo **1 estilo `< 12 px`** (`LUPA` a `10 px`, 4 ocurrencias). Sin emojis; glifos menores (`‹`, `›`, `−`, `×`, `…`).
  - **[OK]** 0 excepciones JS, 0 fallos de contraste AA en modo oscuro, **único junto a P1 con barra de 3 botones 100 % SVG y funcional**, excelente legibilidad y ergonomía general.
- **Fortalezas:** Pulido visual muy limpio y fiel a la app actual (curva de aprendizaje cero), excelente ergonomía (casi todo ≥ 48 dp y ≥ 12 px), 3 botones SVG funcionales, modo oscuro sin un solo fallo de contraste, cero errores JS.
- **Veredicto:** Visual y ergonómicamente es de los más limpios y seguros de implementar sobre el código actual, pero **necesita eliminar las 10 notas `(D##)`**, corregir el contraste de cámara en modo claro (`2.3:1`) y **completar las ~30 funciones stubbeadas o faltantes** que hoy promete en su tabla de cobertura.

---

## Matriz de cobertura completa (42 funciones del inventario × 7 prototipos)

**Criterio estricto:** `✓` presente y verificadamente interactivo al hacer clic sin error · `◐` presente en UI/DOM pero estático, parcial, sin cablear o lanza excepción JS al clic · `✗` ausente.

| # | Función del inventario | P1 | P2 | P3 | P4 | P5 | P6 | P7 |
|---|---|:-:|:-:|:-:|:-:|:-:|:-:|:-:|
| 01 | Portada: accesos Foto / Grabar / Lotes (→ «Capturas rápidas») | ◐ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ |
| 02 | Crear lote (nombre ≤ 100, validación vacío/largo) | ✓ | ◐ | ✓ | ✓ | ✓ | ✓ | ✓ |
| 03 | Renombrar lote | ✓ | ✗ | ✗ | ✓ | ✗ | ◐ | ◐ |
| 04 | Borrar lote (bloqueado con motivo si tiene ítems) | ◐ | ✗ | ◐ | ✓ | ✗ | ◐ | ◐ |
| 05 | Capturar Doc / Foto / Entrevista dentro del lote | ◐ | ◐ | ✓ | ◐ | ✓ | ✓ | ✓ |
| 06 | Documento multipágina (Pág i de N, orig/editada, subir/bajar) | ✓ | ◐ | ✓ | ✓ | ◐ | ◐ | ◐ |
| 07 | Capturar páginas / Volver a sacar | ◐ | ✓ | ✓ | ✓ | ◐ | ◐ | ✓ |
| 08 | Corrección automática por página (+ aviso/confirmación) | ✓ | ◐ | ◐ | ✓ | ◐ | ◐ | ◐ |
| 09 | Editor: recorte con manijas | ✓ | ✗ | ◐ | ✓ | ◐ | ◐ | ◐ |
| 10 | Editor: perspectiva | ✓ | ✗ | ◐ | ◐ | ◐ | ◐ | ◐ |
| 11 | Editor: enderezar (−10°…+10°) | ✓ | ✗ | ◐ | ◐ | ◐ | ✓ | ◐ |
| 12 | Editor: girar izq./der. | ✓ | ✗ | ◐ | ✓ | ◐ | ◐ | ◐ |
| 13 | Editor: filtros (Original / Realzado / B-N) | ✓ | ✗ | ◐ | ✓ | ◐ | ◐ | ✓ |
| 14 | Editor: aplanar / aplicar / restablecer (2 pasos) | ◐ | ✗ | ◐ | ✓ | ◐ | ◐ | ◐ |
| 15 | OCR por página (ver texto) | ✓ | ◐ | ✓ | ✓ | ◐ | ✓ | ✓ |
| 16 | OCR por lote (progreso, cancelar, resumen) | ✓ | ◐ | ✓ | ✓ | ✓ | ✓ | ◐ |
| 17 | OCR: copiar / volver a reconocer (+ aviso falta modelo) | ✓ | ✗ | ✓ | ✓ | ◐ | ◐ | ✓ |
| 18 | Cámara: modos doc/foto, ráfaga, obturador, contador, Listo(n) | ◐ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ |
| 19 | Cámara: eliminar última (ícono vectorial + armado 5 s) | ✓ | ✓ | ✓ | ✓ | ◐ | ◐ | ◐ |
| 20 | Visor de foto: zoom (%/doble-tap) + anterior/siguiente | ✓ | ✗ | ◐ | ✓ | ◐ | ◐ | ✓ |
| 21 | Entrevista: consentimiento (fórmula, registrar / no consiente) | ◐ | ✓ | ✓ | ◐ | ✓ | ◐ | ◐ |
| 22 | Entrevista: grabar / pausar / reanudar / detener | ◐ | ◐ | ✓ | ✓ | ✓ | ✓ | ✓ |
| 23 | Entrevista: marcas («Marcar momento») | ✓ | ◐ | ✓ | ✓ | ✓ | ✓ | ✓ |
| 24 | Entrevista: micrófono/BT + copia externa/nube | ✓ | ✗ | ✓ | ✗ | ◐ | ◐ | ✗ |
| 25 | Entrevista: interrupción por llamada + continuar | ◐ | ✗ | ✗ | ✗ | ✗ | ◐ | ✗ |
| 26 | Entrevista detenida: reproductor propio + marcar consent. aquí | ◐ | ◐ | ◐ | ◐ | ✓ | ◐ | ◐ |
| 27 | Transcripción: en curso (fase/%) + cancelar | ✓ | ◐ | ◐ | ◐ | ✓ | ◐ | ✗ |
| 28 | Transcripción: separar hablantes + renombrar hablante | ◐ | ◐ | ◐ | ◐ | ✓ | ◐ | ◐ |
| 29 | Transcripción: copiar / editar / volver / borrar | ✓ | ✗ | ◐ | ◐ | ◐ | ◐ | ◐ |
| 30 | Transcripción vacía («No se detectó habla») / error modelos | ✗ | ✗ | ◐ | ✗ | ✗ | ✓ | ✗ |
| 31 | Ficha: todos los campos (título..derechos + participantes) | ✓ | ◐ | ✓ | ◐ | ◐ | ✓ | ◐ |
| 32 | Ficha: «De la captura · revisar» + Confirmar | ✓ | ◐ | ✓ | ◐ | ✓ | ◐ | ◐ |
| 33 | Mover ítem a otro lote | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ |
| 34 | Borrar ítem / página (confirmar o deshacer; última protegida) | ◐ | ✓ | ✓ | ✓ | ✓ | ✓ | ◐ |
| 35 | Exportar: resumen + excluidos + ZIP PC + compartir/guardar | ◐ | ◐ | ✓ | ◐ | ✓ | ◐ | ◐ |
| 36 | Exportar: paquete EntropIA + huella + acuse 8-hex + borrar | ◐ | ◐ | ✓ | ✓ | ◐ | ◐ | ◐ |
| 37 | Ajustes: fórmula consentimiento + defectos ficha (5 campos) | ✓ | ✓ | ✓ | ✓ | ✓ | ◐ | ◐ |
| 38 | Ajustes: GPS + autocorrección (docs/fotos) + OCR automático | ✓ | ◐ | ✓ | ✓ | ◐ | ◐ | ◐ |
| 39 | Ajustes: Clásica/Inteligente/Avanzada + recorte prudente/decid. | ◐ | ◐ | ◐ | ◐ | ◐ | ◐ | ✗ |
| 40 | Ajustes: idioma es/en + licencias (URL/hash) + privacidad | ◐ | ◐ | ◐ | ✓ | ✓ | ◐ | ◐ |
| 41 | Modelos: instalar / actualizar / desde archivo / borrar / espacio | ◐ | ◐ | ◐ | ◐ | ◐ | ◐ | ◐ |
| 42 | Permisos denegados: cámara / micrófono / ubicación (GPS) | ◐ | ◐ | ◐ | ◐ | ◐ | ◐ | ◐ |
| **Total** | **Conteo (42 filas)** | **✓23 ◐18 ✗1** | **✓8 ◐20 ✗14** | **✓22 ◐18 ✗2** | **✓25 ◐14 ✗3** | **✓17 ◐21 ✗4** | **✓13 ◐29 ✗0** | **✓12 ◐25 ✗5** |

---

## Tabla comparativa y ranking entre prototipos

| Pos. | Prototipo | Excepciones JS | Cobertura (✓/◐/✗) | Targets `<48dp` (360) | Texto `<12px` | Fallos AA (L/D) | Emojis / glifos icono | Oclusión barras (A/B) | Leaks `(D##)`/demo | Juicio sintético |
|:-:|---|:-:|:-:|:-:|:-:|:-:|:-:|:-:|:-:|---|
| **1** | **P6 · Instrumento** | **0** | 13 / 29 / **0** | 26 (24×24 cbox) | 504 (9–11px) | 4 / **0** | 0 emoji · `◁○□` 3btn | 1 / 1 (+29px doc) | 4 (simulado/dp) | **Mejor alcance global (0 ausentes) y mejor modo oscuro/cámara**; urge subir tipografía a ≥12px, agrandar checkboxes a 48dp, corregir ámbar claro (`3.26:1`) y cablear botones estáticos + Atrás 3-btn. |
| **2** | **P7 · Archivo refinado** | **0** | 12 / 25 / 5 | **4** (40–42px) | **4** (10px LUPA) | 1 / **0** | **0 emoji · 3btn SVG** | 1 / **0** (+20px aj.) | **10 (`D##`)** | **Más limpio visual y ergonómicamente, menor riesgo de adopción**; debe borrar 10 leaks `(D##)`, arreglar contraste cámara en claro (`2.3:1`) y completar funciones stubbeadas. |
| **3** | **P4 · Una mano** | 1 (`exportar`) | **25** / 14 / 3 | 9 (40px 3btn) | **0** | **0** / 1 (`1.89:1`) | **1 emoji (`🖼`)** · `◀●■` | **0 / 0** | **20 (`D##`)** | **Mejor ergonomía a una mano, 0 oclusiones, único edge-swipe operativo y mayor interactividad (`✓25`)**; arruinado visualmente por 20 anotaciones `(D##)` en pantalla y crash de Exportar. |
| **4** | **P1 · Libreta de campo** | **55** (`go`) | 23 / 18 / 1 | 30 (6–44px) | 90 (8.5–11px) | **0** / 1 (`2.49:1`) | **0 emoji · 3btn SVG** | 3 / 3 (**+81px**) | 6 (`demo`) | **Mejor identidad editorial, set SVG perfecto y editor más real**, pero **inoperable hoy por el shadowing de `go`** (línea 787) + 81 px tapados en fichas. Corregido ese bug, salta al #1–#2. |
| **5** | **P3 · Tierra expresiva** | **0** | 22 / 18 / 2 | 5 (36px sw.) | 22 (11px) | 4 / **4** (`1.03–1.25:1`) | **3 emojis (`📄🎙️🖼️`)** · `◀●■` | **6 / 7** + pill mal ubicada | 2 (`Lightroom`, `D05`) | **Gran IA (búsqueda global, multiselección, 8-hex real)**, pero sufre roturas visuales graves en oscuro (texto negro sobre fondo oscuro), emojis, cámara aplastada y barra de gestos encima de la nav. |
| **6** | **P5 · Flujo guiado** | 1 (`modelos`) | 17 / 21 / 4 | **3** (32–46px) | **0** | **0** / 2 (`1.36:1`) | **1 emoji (`📍`)** · `✕⚑◁○□` | 0 / **42** (3btn tapada) | 2 (`simulada`) | **Concepto guiado muy claro y 0 texto `<12px`**, pero modo oscuro ilegible en el stepper (`1.36:1`), 3 botones completamente tapados/rotos, cámara cortada por tabs y crash al bajar modelo. |
| **7** | **P2 · Captura primero** | **0** | 8 / 20 / **14** | **2** (`32×32` del!) | 64 (11px) | **0 / 0** | 0 emoji · 11 glifos + `◁○□` | **0 / 0** | 1 (`48 dp`) | **Ejecución limpia (0 errores, 0 fallos AA, 0 oclusión)** y excelente concepto de cámara-primero, pero **pierde 14 funciones obligatorias del inventario** (sin editor ni visor) y su papelera mide 32×32 px. |

---

### Recomendación ejecutiva (si hay que elegir base para producción)

Ninguno de los 7 prototipos cumple el 100 % del brief en su estado actual sin correcciones:
1. **Para evolución segura sobre la app actual:** partir de **P7** (limpiar los 10 textos `(D##)`, arreglar el badge `2.3:1` de cámara clara e incorporar las funciones faltantes de **P6** y **P3**).
2. **Para rediseño diferencial:** **P1** (corrigiendo la línea 787 `const go`, el padding inferior de `+81 px` y la micro-tipografía `<12 px`) ofrece la identidad más lograda y el editor/SVG más fiel al brief; **P6** es la mejor referencia para densidad experta, transporte de trabajos en segundo plano y cámara con borrado armado; **P4** aporta el patrón más sólido de *reachability* y gesto atrás predictivo.
