# Rediseño táctil de EntropIA (app móvil)

Estética y uso con los dedos: ninguna edición pide escribir números; la app se ve cuidada y coherente con EntropIA de escritorio.
Fuentes: pedido del usuario (L1), mapa de la interfaz actual (L2) y tokens del escritorio en `EntropIA-Pro-Lite/packages/ui/src/tokens/tokens.css`. Rama `feat/app-movil-completa`, local.

## Specs

- S1 (textual): «quiero que trabjes fuerte en la estetica y funcionalidades de la app, que sean visual y digitalmente elegantes intuitivas faciles d eusar y usables digitalmente usando los dedos, por ejemplo apra la funcion recorte o rotacion hoy hay que escribir, no queiro que se tenga que escribiir ¿me explico??»
- S2 Sin escribir para editar: recorte por rectángulo con caja y manijas que se arrastran; enderezado con regla o dial deslizable con vista en vivo; giro de 90° con botones; perspectiva con 4 esquinas arrastrables. Los campos numéricos de `PageEditor.svelte` (enderezado, recorte x/y/ancho/alto y las 8 coordenadas de respaldo) desaparecen de la vista normal.
- S3 Estética: sistema visual propio, alineado con los tokens del escritorio (color, tipografía, espaciado, radios, movimiento), con contraste AA y modo de movimiento reducido.
- S4 Uso con los dedos: zonas táctiles de 44-48 px como mínimo y acciones principales al alcance del pulgar.
- S5 El original nunca cambia y el contrato `package-v1` no cambia.

## Tasks

| ID | Qué | Specs | Ruta | Estado | Commit |
|---|---|---|---|---|---|
| D1 | Tres direcciones visuales en `design/rediseno-tactil/` (Lotes, Lote, Editor, Entrevista), con un editor interactivo | S1-S4 | 3 diseñadores en paralelo | en curso | — |
| D2 | El usuario elige una dirección | S3 | usuario | pendiente | — |
| R1 | Implementación: se divide en tareas cuando se elija la dirección | S1-S5 | — | pendiente | — |

## Log

- L1 (pedido original, textual): «bien, lo dejo para mas tarde ahora quiero que trabjes fuerte en la estetica y funcionalidades de la app, que sean visual y digitalmente elegantes intuitivas faciles d eusar y usables digitalmente usando los dedos, por ejemplo apra la funcion recorte o rotacion hoy hay que escribir, no queiro que se tenga que escribiir ¿me explico??»
- L2 Mapa: los controles que obligan a escribir están en `PageEditor.svelte:228-231` (enderezado), `:243-246` (recorte x/y/ancho/alto) y `:294,304` (8 coordenadas de respaldo de la perspectiva). No hay tokens: solo `app.css:1-11` y colores sueltos (#555, #08f, #ccc…). Los botones miden unos 32 px. El visor de fotos ya tiene pellizco y arrastre (`photo-viewer-math.ts`). Tokens del escritorio: tema oscuro por defecto `--color-bg:#07080c`, acento `#9aa4c7`; temas `paper` (`#f4eee2`, `#8b4a24`) y `lite` (`#f7f9f8`, `#47776b`); escala 11-30 px; radios de 6 a 12; espaciado de 4 a 32 px.
- L3 Diseño: `design/rediseno-tactil/` con las direcciones 01-archivo-nocturno, 02-papel-de-campo y 03-campo-claro.
