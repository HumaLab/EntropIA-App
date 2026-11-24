# Rediseño táctil de EntropIA (app móvil)

Estética y uso con los dedos: ninguna edición pide escribir números; la app se ve cuidada y coherente con EntropIA de escritorio.
Fuentes: pedido del usuario (L1), mapa de la interfaz actual (L2) y tokens del escritorio en `EntropIA-Pro-Lite/packages/ui/src/tokens/tokens.css`. Rama `feat/app-movil-completa`, local.

## Specs

- S1 (textual): «quiero que trabjes fuerte en la estetica y funcionalidades de la app, que sean visual y digitalmente elegantes intuitivas faciles d eusar y usables digitalmente usando los dedos, por ejemplo apra la funcion recorte o rotacion hoy hay que escribir, no queiro que se tenga que escribiir ¿me explico??»
- S2 Sin escribir para editar: recorte por rectángulo con caja y manijas que se arrastran; enderezado con regla o dial deslizable con vista en vivo; giro de 90° con botones; perspectiva con 4 esquinas arrastrables. Los campos numéricos de `PageEditor.svelte` (enderezado, recorte x/y/ancho/alto y las 8 coordenadas de respaldo) desaparecen de la vista normal.
- S3 Estética: sistema visual propio, alineado con los tokens del escritorio (color, tipografía, espaciado, radios, movimiento), con contraste AA y modo de movimiento reducido.
- S4 Uso con los dedos: zonas táctiles de 44-48 px como mínimo y acciones principales al alcance del pulgar.
- S5 El original nunca cambia y el contrato `package-v1` no cambia.
- S6 Valores por defecto (textual): «tambien intentar que los campos tenga unos valores pro defecto utiles, por ejemplo, fecha poner por defecto al fecha y hora del suistema, ubicacion lo mismo, titulo poner doc 00001 , entrevista 00001 etc etc, me explico???» y «intentar que ningun campo pro defecto esté vacío». Decisión del usuario: «Entrevistas sí; documentos y fotos, marcados (Recomendado)»:
  - S6a título numerado por tipo y global en el teléfono: «Documento 00001», «Foto 00001», «Entrevista 00001» (en: Document/Photo/Interview);
  - S6b entrevista: fecha y hora de la grabación y lugar (GPS si está prendido y hay fix; si no, el lugar de Ajustes), sin marca;
  - S6c documento y foto: fecha y lugar de captura, marcados «De la captura · revisar» hasta que el usuario los edite o confirme con un toque; un dato marcado sin confirmar no se exporta, y Exportar avisa cuántos quedan sin revisar;
  - S6d los demás campos se completan desde Ajustes (investigador, proyecto, archivo/procedencia, derechos, idioma; para el idioma, el de la app). Nunca se inventan descripción ni temas;
  - S6e el contrato `package-v1` no cambia.

## Tasks

| ID | Qué | Specs | Ruta | Estado | Commit |
|---|---|---|---|---|---|
| D1 | Tres direcciones visuales en `design/rediseno-tactil/` (Lotes, Lote, Editor, Entrevista), con un editor interactivo | S1-S4 | 3 diseñadores en paralelo | hecha | 703b705 |
| D2 | El usuario elige una dirección | S3 | usuario | hecha: 01-archivo-nocturno | — |
| R1 | Base visual: tokens de «Archivo nocturno» en `app.css`, logo «e» en SVG, encabezado y navegación, botones, filas, chips, foco; pantallas Lotes y Lote (`App.svelte`) | S3, S4 | worker | hecha | 26305c7 |
| R2 | Editor táctil: caja de recorte con manijas, regla de enderezar, girar 90°, perspectiva con lupa, filtros como chips; sin campos numéricos. Restyle de `DocumentScreen` y `PhotoScreen` | S2-S5 | worker | hecha | 379a986 |
| R3 | Entrevista: reloj grande, onda de nivel, franja de consentimiento, Pausa y Detener circulares, «Marcar momento», avisos | S3, S4 | worker | hecha | 4f29cfb |
| R4 | Resto: Exportar, Ajustes, Ficha, borrado y visor de fotos con el mismo sistema | S3, S4 | worker | hecha | 68c41fe |
| R6 | Valores por defecto de la ficha | S6 | worker | hecha | c16c075, 15268e4 |

## Log

- L1 (pedido original, textual): «bien, lo dejo para mas tarde ahora quiero que trabjes fuerte en la estetica y funcionalidades de la app, que sean visual y digitalmente elegantes intuitivas faciles d eusar y usables digitalmente usando los dedos, por ejemplo apra la funcion recorte o rotacion hoy hay que escribir, no queiro que se tenga que escribiir ¿me explico??»
- L2 Mapa: los controles que obligan a escribir están en `PageEditor.svelte:228-231` (enderezado), `:243-246` (recorte x/y/ancho/alto) y `:294,304` (8 coordenadas de respaldo de la perspectiva). No hay tokens: solo `app.css:1-11` y colores sueltos (#555, #08f, #ccc…). Los botones miden unos 32 px. El visor de fotos ya tiene pellizco y arrastre (`photo-viewer-math.ts`). Tokens del escritorio: tema oscuro por defecto `--color-bg:#07080c`, acento `#9aa4c7`; temas `paper` (`#f4eee2`, `#8b4a24`) y `lite` (`#f7f9f8`, `#47776b`); escala 11-30 px; radios de 6 a 12; espaciado de 4 a 32 px.
- L3 Diseño: `design/rediseno-tactil/` con las direcciones 01-archivo-nocturno, 02-papel-de-campo y 03-campo-claro.
- L4 Handoff: el usuario eligió `design/rediseno-tactil/01-archivo-nocturno.html` (canvas: Chosen). 02 y 03 quedan como alternativas. Implementación en R1-R4: R1 primero, porque es la base; después R2, R3 y R4 en paralelo, con archivos separados.
- L5 R1 (`26305c7`): tokens y clases en `app.css`, `lib/ui/` (Logo, Icon, TopBar), Lotes y Lote rediseñados. Sin barra de espacio del dispositivo ni barra de pestañas: no hay datos ni comportamiento reales que mostrar. El bloque LEGACY COMPAT de `app.css` se borra pantalla por pantalla en R2-R4.
- L6 R2 (`379a986`): `PageEditor` se reescribió: recorte con 8 manijas y cuerpo arrastrable, perspectiva con lupa, regla de enderezar (−15 a +15°, paso 0,5°, se traba en 0, se maneja con teclado), giro de 90° y filtros como chips. **Sin `type=number`.** Geometría pura en `crop-box.ts` y `straighten-dial.ts`, con 22 tests. Documento y Foto rediseñados; borrar una página pide confirmación dos veces. 271 tests.
- L7 R3 (`4f29cfb`): Entrevista rediseñada, solo en lo visual: reloj grande, onda de 44 barras, franja de consentimiento, chip de micrófono, avisos con ícono, Pausa y Detener circulares de 84 px, «Marcar momento». La lógica no cambió; pasan 276 tests. Durante una pausa por llamada, Reanudar aparece solo en el aviso.
- L8 R4 (`68c41fe`): Exportar, Ajustes (GPS como interruptor, idioma segmentado, licencias), Ficha, borrado y visor rediseñados; se borró el bloque LEGACY COMPAT de `app.css`. 276 tests, 0 errores de check. La implementación de 01-archivo-nocturno quedó completa (R1-R4).
- L9 R5 pulido (`8548b03`), verificado en el S22 con capturas por adb: margen lateral de `.page`, logo geométrico real (trazado comparado con el PNG), filas de lote con menú «Más opciones», zona del pulgar despejada de la barra de navegación. El usuario pidió: «NO USAR FRASES HECHAS O SLOGANS O FRASES Que SUENEN A TEXTO GENERADO POR IA, ES UNA APP ACADÉMICA». Se sacaron «Archivo de campo», «Tu archivo, a mano», «Todo se edita con los dedos» y «Al alcance del pulgar · sin formularios largos»; Ajustes muestra «Desarrollado por HLab · hlab.com.ar». Incidente: el worker, al navegar el build anterior, tocó «Borrar» en el lote vacío «Prueba 1» y lo borró; lo recreó vacío y con el mismo nombre, pero cambiaron su id y su fecha.
- L10 El usuario eligió «Entrevistas sí; documentos y fotos, marcados (Recomendado)» después de que se le explicó que, en Dublin Core, la fecha y el lugar de un documento son los del documento y no los de la captura. Los créditos dicen «Desarrollado por HLab».
- L11 R6: títulos numerados con contador global por tipo, dentro de la misma transacción, sin reusar números; migración v3 (`items.provisional_json`); fecha y lugar de documentos y fotos marcados; lo marcado sin confirmar no se exporta, y Exportar muestra cuántos ítems quedan así. El verificador encontró un bloqueante: `current_location` no tenía permiso. Corregido (`15268e4`), con un test que obliga a que cada comando tenga su permiso y con el contador blindado. La fecha de la entrevista pasa a ser la del inicio de la grabación. 299 tests de vitest y todos los de Rust.
- L12 Revisión nativa de R6 (c16c075..): aprobada. R1-001 (un título escrito a mano con un número de 64 bits desbordaba el contador) se corrigió (`cf675a9`): los números de más de 9 dígitos no cuentan y la suma se hace con control de desborde; tiene su test. Avisos pendientes: R3-001 (falta un test del cableado de «Confirmar») y R3-002 (comparación con o sin espacios al limpiar marcas, latente).
