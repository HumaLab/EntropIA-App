# Fase 3: app Android, primera versión

La app de verdad: lotes, documentos, fotos y entrevistas con ficha y consentimiento, exportación del paquete v1 y borrado con acuse de recibo.
Fuentes: `PLAN.md` «Fase 3» (líneas 450-505), `spec/package-v1.md` (contrato) y `docs/fase-0-resultados.md` (decisiones técnicas). Rama `feat/fase-3-app`, local.

## Specs

- S1 (textual): «seguimos con la fase 3»
- S2: «Imprescindible» de la Fase 3 de `PLAN.md`, textual:
  - S2a Lotes: «lista, crear, renombrar y espacio usado.»
  - S2b Lote: «sus capturas con estado y fecha; botones Documento, Foto y Entrevista; Exportar.»
  - S2c Documento: «captura de varias páginas con la cámara de la app; recortar, enderezar y rotar cada página; reordenar y borrar páginas; ficha. El original siempre se guarda con sus píxeles sin tocar, y la edición es un archivo aparte. Volver a sacar una página crea una página nueva.»
  - S2d Foto: «cámara a la resolución definida en la fase 0, en JPEG y sin recorte automático; ficha.»
  - S2e Entrevista: «ficha previa (participantes, lugar, idioma); consentimiento oral con sus tres estados y sus dos permisos; grabación con tiempo, nivel de audio y pausa, que sigue con la pantalla apagada y sobrevive a un cierre; ficha final.»
  - S2f Exportar: «resumen, tamaño y huella; comprobar el espacio libre antes de empezar; generar el paquete solo con entrevistas `granted`, cumpliendo los límites del contrato; compartirlo o guardarlo en una carpeta; el zip queda en la app hasta que se confirme el acuse de recibo o el usuario lo borre.»
  - S2g Borrar: «nunca automático»; recordar qué revisión de cada ítem viajó en qué paquete; acuse de recibo coincidente → borrar todo lo que viajó; no coincidente → cada ítem a mano, con aviso; lo que no viajó nunca entra en un borrado en bloque.
  - S2h Ajustes: «fórmula de consentimiento; datos por defecto de la ficha y GPS; idioma de la app (`es` y `en`).»
- S3: «Tests» de la Fase 3 de `PLAN.md` (líneas 491-502).
- S4: Consentimiento según `PLAN.md` «Consentimiento oral» (puntos 1-10) y `spec/package-v1.md`.

## Tasks

| ID | Qué | Specs | Ruta | Estado | Commit |
|---|---|---|---|---|---|
| T1 | Modelo de datos local (SQLite en Rust): lotes, ítems, páginas, archivos, ficha, consentimiento, marcadores, revisiones, exportaciones; comandos | S2a, S2b, S2g | worker | hecha: 22 tests | ver L2 |
| T2 | Navegación y pantallas de Lotes y Lote; se retiran las secciones de prueba de la fase 0 | S2a, S2b | worker | hecha (falta tocarla en el teléfono) | 3402418, 42d94fe |
| T3 | Documento: varias páginas con CameraX, edición (recorte, enderezado, rotación) como archivo aparte, reordenar y borrar, ficha | S2c | worker | hecha (falta tocarla en el teléfono) | cacd2ba, 0b4db1b |
| T4 | Foto: CameraX, JPEG, ficha | S2d | worker | hecha (falta tocarla en el teléfono) | 0b4db1b |
| T5 | Entrevista: ficha previa, consentimiento guiado (3 estados, 2 permisos, marcado después), grabación con nivel y marcadores, ficha final | S2e, S4 | worker | hecha y probada en el S22 | 371e2d6, 8557d75 |
| T6 | Exportar paquete v1 (Rust): BagIt, Zip64, límites, solo `granted`, huella, compartir y guardar; validado con `spec/tools/validate-package.py` | S2f, S3 | worker | hecha y validada con un paquete real del S22 | 0e4420d, cf15ebe |
| T7 | Borrado con acuse de recibo | S2g | worker | hecha (falta probarla en el teléfono) | e9dfe27 |
| T8 | Ajustes: fórmula, valores por defecto de la ficha, GPS e idioma `es`/`en` | S2h | worker | hecha; el GPS en las fotos queda como «próximamente» | e9dfe27 |
| T9 | Prueba manual en el S22 y con Lite/Pro | S3 | usuario | pendiente | — |

## Log

- L1 (textual): «seguimos con la fase 3». Viene de la fase 1 cerrada (rama `feat/fase-1-formato-paquete`, 933b19e).
- L2: T1 hecha en 88f3c80.
  - Módulo `src/store/`: SQLite con rusqlite `bundled`, migraciones versionadas y 23 comandos.
  - La revisión sube una vez por cada cambio. Los originales y el audio no se pueden modificar.
  - Acuse: sha256 de las líneas `id:revision\n` ordenadas por id, primeros 8 hex. Esa definición se agregó al contrato (`spec/package-v1.md` «Acuse de recibo», vector `a:1`, `b:2` → `6408fdc5`) porque Lite/Pro tiene que calcular exactamente lo mismo.
  - Borrado en bloque: solo con acuse confirmado y la misma revisión.
  - Dependencias nuevas: rusqlite 0.32, uuid 1, chrono 0.4, sha2 0.10.
- L3: T2 hecha (3402418). App con enrutador por hash, pantallas Lotes y Lote, el resto como pantallas vacías, `src/lib/store.ts` con tipos y 44 tests de Vitest. Se retiraron las secciones de prueba de la fase 0. Defecto encontrado en la revisión del parent: Tauri 2 espera los argumentos en camelCase, y la interfaz los mandaba en snake_case. Corregido con `rename_all = "snake_case"` en los 23 comandos (42d94fe). La versión quedó instalada en el S22.
- L4: T3 y T4 hechas en 0b4db1b.
  - CameraX: sesión de varias páginas y foto única, JPEG con calidad 90, tope de 100 MP y sin ubicación.
  - Editor nativo: recorte, enderezado y rotación; el resultado es un archivo `edited` aparte y el original no se toca.
  - Miniaturas en `cacheDir/thumbs`; «Volver a sacar» crea una página nueva; ficha Dublin Core por tipo.
  - Pasan 73 tests de Vitest y 24 de Rust.
  - Agregado por el parent: protocolo `asset` habilitado solo para `$APPCACHE/thumbs/**`, y `img-src` con `asset: http://asset.localhost`, para que se vean las miniaturas.
  - Pendiente: tocarla en el S22 (T9).
- L5: Prueba del usuario en el S22, con capturas, y correcciones:
  - Error «metadata.title is required»: las capturas nuevas toman un título por defecto (246aeb7).
  - Botones de CameraX bajo la barra del sistema, vista previa recortada al 20:9 cuando se guardaba en 4:3, y miniatura de 512 px agrandada que se veía borrosa. Corregido con insets, 4:3 de lo que se ve a lo que se guarda, vista de 2048 px y visor con zoom (c64be87). El archivo guardado tiene 12,5 MP y pesa 2,3 MB con calidad 90.
  - Los ítems de la lista no se podían abrir: ahora son enlaces (1794c34).
  - «no deberia guardarse un registro sin foto» (textual): documentos y fotos se crean solo después de una captura; cancelar no crea nada (b470e82).
  - El usuario confirmó que todo lo demás funciona: «ok todo».
- L6: Prueba de la entrevista en el S22: todo funciona. Defecto: después de «Continuar», recargar la pantalla volvía a mostrar el aviso de interrumpida y «Continuar»; tocarlo daba «Ya hay una grabación activa». Ahora la pantalla mira primero si hay una grabación en curso (8557d75). Confirmación del usuario (textual): «funciona».
- L7 (textual): «Hecho». Exportación real en el S22 del lote «Prueba 1»:
  - 6 ítems: un documento en revisión 7, 2 fotos y 3 entrevistas con `granted` y 2 marcadores cada una; 14,9 MB. La pantalla mostró la huella `8cad6997` y el acuse esperado `2c0b163e`.
  - Guardado en Descargas. En la PC, `validate-package.py` dio «PACKAGE: VALID (6 items, 0 skipped)», y la huella recalculada coincide.
  - Se borró la copia de la PC.
  - Pendiente para T7: el nombre del zip es por lote, así que una segunda exportación sobrescribe la anterior; agregarle fecha y hora.
- L8: Prueba de T7 y T8 en el S22.
  - Acuse `00000000`: no coincide, no se borró nada.
  - Acuse correcto y confirmación: se borraron los 6 ítems de «Prueba 1». El usuario se sorprendió, aunque fue el borrado que confirmó (textual: «si, confirme el borrado»).
  - Mejoras (`fix(mobile): explain bulk deletion…`):
    - la confirmación dice cuántos ítems y de qué lote;
    - aviso persistente en el lote después del borrado en bloque;
    - la tarjeta del último paquete se oculta si su zip ya no existe;
    - los paquetes cuyos ítems ya no están solo ofrecen «Borrar paquete»;
    - el botón del GPS indica la acción: «Prender GPS» o «Apagar GPS».
  - Antes se corrigió el contraste de la fórmula y de los mensajes (e96fc08).
