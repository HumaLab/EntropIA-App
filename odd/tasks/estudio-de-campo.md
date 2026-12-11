# Estudio de Campo — Refinamiento UI/UX móvil (Android)

Implementación incremental de la Propuesta B refinada («Estudio de Campo») sobre la base `0.1.41` («Archivo nocturno»), manteniendo el 100 % de las funcionalidades existentes.

## Specs

- S1 (textual): «listo, me gusta, aplicalo, intentá mantener siempre la msima familia de fuentes, no usar en ningun lugar TNR o similares, me gusta las tipo arial o por el estio, que es la que ma susa la app de hecho». Una sola familia sans-serif limpia en toda la app (cero Georgia / Times New Roman / serif).
- S2 (textual): «en la portada no quiero que diga 'Archivo de campo offline ·', deja la version y en todo cado HLab - version nnn, quiero que saque tmabien local sin nube (es muy IA Slop)». Portada limpia con `HLab · versión X.Y.Z`, sin píldora «Local · Sin nube», tarjeta «Continuar último lote» y los 3 accesos rápidos (`Foto · Grabar · Lotes`).
- S3 Tokens cerrados y micro-interacciones Appllama: 4 radios, tipografía ≥ 12 px sin textos de 9–10 px, `tabular-nums` en contadores/relojes/tamaños, feedback táctil press-in (`scale(0.97)` 110 ms) y `@media (prefers-reduced-motion: reduce)`.
- S4 Ajustes y Modelos: tarjeta «Gestionar modelos» arriba en Ajustes (1 toque, sin scrollear) y botón `<` en Modelos vuelve siempre a Ajustes (nunca a Portada).
- S5 Lotes, Lote y Exportar: buscador instantáneo en Lotes; barra de captura fija abajo en Lote (zona pulgar) + Exportar accesible; pestañas limpias en Exportar (`Archivos PC (ZIP)` / `Paquete EntropIA`) con margen inferior holgado.
- S6 Documento y Entrevista: pestañas `Contenido · Texto OCR · Ficha` + conmutador Lista/Cuadrícula 2×2 en Documento; pestañas `Audio · Transcripción · Ficha` + reproductor compacto sticky + búsqueda inline y hablantes diferenciados en Entrevista/Transcripción.

## Tasks

| ID | Tarea | Specs | Estado | Commit |
|---|---|---|---|---|
| U1 | Tipografía sans única, tokens cerrados, micro-interacciones, Portada limpia (`HLab · versión`) y Ajustes/Modelos | S1, S2, S3, S4 | hecha | 2c94e6d |
| U2 | Lotes (buscador), Lote (barra de captura en zona pulgar) y Exportar (pestañas + margen inferior) | S5 | hecha | 5ae3889, be132aa |
| U3 | Documento (pestañas + cuadrícula 2×2) y Entrevista/Transcripción (pestañas + reproductor sticky + búsqueda inline + hablantes) | S6 | hecha | a47b576 |
| U4 | Suite unitaria + E2E completa (13/13) en emulador Android | S1–S6 | hecha | — |

## Log

- L1 Pedido del usuario (S1–S6): aplicar el diseño refinado «Estudio de Campo» (Propuesta B) manteniendo una única familia sans-serif (sin serif / TNR / Georgia), portada limpia con `HLab · versión` sin badges de AI slop.
- L2 U1–U4 completados en `feat/estudio-de-campo` (`2c94e6d`, `5ae3889`, `a47b576`, `be132aa`). Pruebas: `vitest` 977/977, `svelte-check` 0 errores, E2E Android **13/13 en verde** (`run-20261211-052113`, `run-20261211-052750`, `run-20261211-053713`).
- L3 Mergeo a `main` (`58b0ffd`), versión **0.1.42 (1042)** publicada en prueba interna de Google Play; APK firmado y universal descargado en `/tmp/entropia-ml/s22-apk/entropia-0.1.42-universal-signed.apk` (firmante verificado `662b1e6a…00da`).
