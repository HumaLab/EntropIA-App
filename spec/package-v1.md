# Formato del paquete v1 (contrato EntropIA App ↔ Lite/Pro)

Es el contrato entre la app y el escritorio. La app exporta, Lite/Pro importa.

Lectura de las reglas: **«tiene que»** = MUST, **«conviene»** = SHOULD (RFC 2119).
Claves y valores técnicos van en inglés. El texto libre (títulos, fórmula,
marcadores) va en el idioma de captura.

Valida con `package-v1.schema.json`. Lo que el schema no puede expresar está en
«Reglas fuera del schema». Cada regla rota da un código de error estable
(tabla «Códigos de error»).

## Decisiones

| Tema | Decisión |
|---|---|
| Contenedor | Zip con estructura BagIt (RFC 8493), entradas en modo *store*, Zip64 |
| Manifiesto | `data/entropia-package.json`, versión 1, claves en inglés |
| Fotos | JPEG (`.jpg`), hasta 100 MP; el original no se toca; sin ubicación salvo GPS prendido |
| Audio | AAC-LC en ADTS (`.aac`), 48 kHz, mono, 128 kbps; un archivo por entrevista, inmutable |
| Duración | `duration_ms` = tramas × 1024 × 1000 / 48000, redondeado; tolerancia `\|declarado − contado\| ≤ 22 ms` (una trama de 1024/48000 s = 21,333… ms más redondeo) |
| Corte | Se sigue en el mismo archivo y se deja la marca `corte` |
| Consentimiento | Estado `pending` / `granted` / `denied`; solo viaja `granted`; dos permisos aparte |
| Huella | Primeros 8 hex del sha256 de `manifest-sha256.txt` |
| Versionado | `schema_version` entero; versión futura se rechaza; campos extra se ignoran |

## Contenedor

- El paquete es un zip. El nombre del archivo conviene que sea
  `<lote>.entropia.zip`. Sigue siendo un zip que cualquier sistema abre.
- Todas las entradas de contenido tienen que usar modo *store* (sin compresión).
  Fotos y audios ya están comprimidos. El importador tiene que aceptar también
  *deflate*, pero el exportador tiene que escribir *store*.
- Zip64: el exportador tiene que emitir estructuras Zip64 cuando el paquete
  supera 4 GiB o 65 535 entradas (conviene emitirlas siempre). El importador
  tiene que leer Zip64.
- Estructura BagIt dentro del zip:

```text
<lote>.entropia.zip
  bagit.txt
  bag-info.txt
  manifest-sha256.txt
  tagmanifest-sha256.txt
  data/
    entropia-package.json
    items/...
```

- `bagit.txt` tiene que contener `BagIt-Version: 1.0` y
  `Tag-File-Character-Encoding: UTF-8`.
- `bag-info.txt` tiene que contener `Payload-Oxum: <bytes>.<archivos>`: suma de
  los bytes de todo `data/` y cantidad de archivos de `data/` (incluido el
  manifiesto). Puede traer más campos; el importador los ignora.
- `manifest-sha256.txt` tiene que traer una línea
  `<sha256>  data/<ruta>` (dos espacios) por cada archivo de `data/`,
  incluido `data/entropia-package.json`.
- `tagmanifest-sha256.txt` tiene que traer el sha256 de `bagit.txt`,
  `bag-info.txt` y `manifest-sha256.txt`.
- No tiene que existir `fetch.txt`: el paquete trae todos sus archivos.
- **Huella:** los primeros 8 caracteres hex del sha256 de los bytes exactos de
  `manifest-sha256.txt`. La app y Lite/Pro la muestran para confirmar que se
  importó el paquete correcto.

Reglas del zip (el importador las valida antes de escribir nada; las rutas se
tratan solo como nombres de entrada, nunca como rutas del disco):

- Sin rutas absolutas (`/x`, `C:...`, `\`), sin segmentos `..`, sin barras
  invertidas. Toda entrada de archivo tiene que ser un tag file o colgar de
  `data/`.
- Sin enlaces simbólicos, sin entradas cifradas, sin nombres duplicados.
- Dos nombres que solo difieren por mayúsculas o por normalización Unicode
  (comparar con NFC + casefold) chocan: se rechazan.
- La cantidad de entradas se mira en el final del zip antes de leer el índice,
  y tiene un tope (ver «Límites»).
- Los tamaños y checksums se cuentan sobre los bytes que realmente se
  descomprimen.

## Manifiesto (`data/entropia-package.json`)

Objeto raíz:

| Campo | Tipo | Req. | Significado y reglas |
|---|---|---|---|
| `schema_version` | entero ≥ 1 | sí | Versión mayor del contrato. Hoy vale 1. Mayor que 1 se rechaza (`future_schema_version`). |
| `app` | objeto | sí | Quién exportó. |
| `app.version` | texto | sí | Versión de la app, ej. `0.1.0`. |
| `batch` | objeto | sí | El lote exportado. |
| `batch.id` | texto `^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$` | sí | Id estable del lote. Nunca se reutiliza. |
| `batch.name` | texto 1–200 | sí | Nombre humano, ej. `Archivo General, caja 12`. |
| `batch.created_at` | fecha-hora RFC 3339 con zona | sí | Creación del lote, ej. `2026-11-23T10:15:00-03:00`. |
| `items` | lista 1–100 000 | sí | Documentos, fotos y entrevistas. Un paquete trae todos los ítems **exportables** del lote, en su última revisión; no hay exportación parcial en v1. La app deja afuera, y los lista en «No se exportan» de su pantalla Exportar, las entrevistas sin consentimiento otorgado (`pending`, `denied`) y los ítems sin contenido (entrevista sin audio, foto o página sin original, documento sin páginas). Un ítem importado antes que falta en un paquete nuevo (por ejemplo, una entrevista cuyo consentimiento dejó de estar otorgado) se trata como «ya no está en el lote»: se conserva y se informa, no es un error. Si no queda ningún ítem exportable, la app no genera el paquete («No hay contenido para exportar»), así que un paquete válido siempre trae al menos un ítem. |

Campos no listados en cualquier objeto se ignoran (el importador no los lee).

### `items[]`

| Campo | Tipo | Req. | Significado y reglas |
|---|---|---|---|
| `id` | texto `^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$` | sí | Único en el paquete. Junto a `batch.id` identifica al ítem en todas las PCs. |
| `revision` | entero ≥ 1 | sí | Sube con cualquier cambio: ficha, páginas, orden, consentimiento o marcadores. |
| `type` | `document` \| `photo` \| `interview` | sí | Define qué campos lleva (ver abajo). |
| `captured_at` | fecha-hora RFC 3339 con zona | sí | La app la guarda sola al capturar. |
| `metadata` | objeto | sí | Ficha Dublin Core simple (ver tabla). `title` es obligatorio. |
| `pages` | lista 1+ | solo `document` | Páginas en orden: el orden de la lista es el orden. |
| `files` | lista 1–2 | solo `photo` / `interview` | Foto: original + como mucho una editada. Entrevista: exactamente un audio. |
| `participants` | lista de `{name, role}`, opcional y puede estar vacía | solo `interview` | `name` 1–200 (vale seudónimo), `role` `interviewer` \| `interviewee`. |
| `consent` | objeto | solo `interview` | Consentimiento oral (ver tabla). |
| `markers` | lista de `{ms, text}` | solo `interview`, opcional | `ms` entero ≥ 0, `text` 1–500. |
| `recognized_text` | objeto, opcional | solo `photo` | Texto reconocido en el teléfono (ver tabla). Solo está cuando el teléfono tiene texto guardado. |
| `transcript` | objeto, opcional | solo `interview` | Transcripción de la entrevista en el teléfono (ver tabla). Solo está cuando el teléfono tiene transcripción guardada. |

### `pages[]` (documento)

| Campo | Tipo | Req. | Significado y reglas |
|---|---|---|---|
| `page_id` | texto, mismo formato que `id` | sí | Estable: no cambia aunque la página se mueva. Único en el paquete. |
| `files` | lista 1–2 | sí | Exactamente un `original` y como mucho un `edited`. |
| `recognized_text` | objeto, opcional | no | Texto reconocido en el teléfono (ver tabla). Solo está cuando el teléfono tiene texto guardado para esa página. |

### `recognized_text` (texto reconocido en el teléfono)

| Campo | Tipo | Req. | Significado y reglas |
|---|---|---|---|
| `text` | texto (puede estar vacío) | sí | Texto reconocido por el modelo en el teléfono. Vacío significa que se reconoció y no se encontró nada. |
| `model_id` | texto 1–200 | sí | Id del modelo en el teléfono, ej. `ocr`. |
| `model_version` | texto 1–200 | sí | Versión del modelo. |
| `model_sha256` | uno o más sha256 en minúsculas, unidos por `+` | sí | Sha256 de los pesos del modelo, en el orden en que el productor lista los archivos del modelo (ej. detector y luego reconocedor), para que los modelos de varios archivos conserven la procedencia completa. |
| `updated_at` | fecha-hora RFC 3339 con zona | sí | Cuándo se guardó el texto. |

- Dónde va: en cada elemento de `pages[]` de los ítems `document`, y a nivel de ítem en los ítems `photo` (la foto no tiene `pages[]`). A nivel de ítem solo vale en `photo`: en `document` e `interview` se rechaza (`schema_violation`). Solo está cuando el teléfono tiene texto guardado; ausente significa que nunca se reconoció.
- Es OCR local del teléfono, con la procedencia del modelo que lo produjo. Es informativo y no está revisado: los lectores conviene que lo muestren o lo usen para buscar, sin tratarlo como transcripción verificada.
- No forma parte del digest del ítem: el texto se puede reconocer después de exportar sin subir la `revision`, así que no tiene que crear un `revision_content_conflict`.
- No es una lista de archivos: no suma ningún archivo al paquete (la BagIt, el `Payload-Oxum` y las reglas de rutas no cambian).

### `transcript` (transcripción de la entrevista en el teléfono)

| Campo | Tipo | Req. | Significado y reglas |
|---|---|---|---|
| `segments` | lista 1–10 000 de `{start_ms, end_ms, text, speaker?}` | sí | Un segmento por tramo con voz, en orden de `start_ms` (y `end_ms` en caso de empate), sin solaparse (`siguiente.start_ms >= anterior.end_ms`). Cada uno cumple `0 ≤ start_ms < end_ms ≤ duration_ms + 1 500` (tolerancia de relojes como en marcadores, ver «Tiempos»), `text` 1–5 000 caracteres (sin contar blancos de los bordes). |
| `segments[].speaker` | texto 1–200, opcional | no | Etiqueta del hablante (ej. `1`, `2`). Cuando `diarized` es `true`, todos los segmentos la traen; cuando es `false`, ninguno la trae. |
| `models` | lista 1–10 de `{model_id, model_version, model_sha256}` | sí | Todos los modelos usados (transcriptor, VAD, diarización), en el orden en que se aplicaron. `model_id` y `model_version` 1–200, `model_sha256` uno o más sha256 en minúsculas, unidos por `+` en el orden en que el productor lista los archivos del modelo (como `recognized_text`), para que los modelos de varios archivos (Moonshine trae seis) conserven la procedencia completa. |
| `diarized` | bool | sí | `true` si se separaron hablantes al transcribir; entonces cada segmento trae `speaker`. |
| `created_at` | fecha-hora RFC 3339 con zona | sí | Cuándo se guardó la primera transcripción. Volver a transcribir conserva este valor. |
| `updated_at` | fecha-hora RFC 3339 con zona | sí | Cuándo se guardó esta transcripción (reemplazo atómico). |

- Dónde va: a nivel de ítem en los ítems `interview`. En `document` y `photo` se rechaza (`schema_violation`). Solo está cuando el teléfono tiene transcripción guardada; ausente significa que nunca se transcribió. `recognized_text` sigue prohibido en entrevistas.
- Es transcripción local del teléfono, con la procedencia de cada modelo que la produjo. Es informativa y no está revisada: los lectores conviene que la muestren o la usen para buscar, sin tratarla como transcripción verificada.
- No forma parte del digest del ítem: se puede transcribir después de exportar sin subir la `revision`, así que no tiene que crear un `revision_content_conflict`.
- No es una lista de archivos: no suma ningún archivo al paquete (la BagIt, el `Payload-Oxum` y las reglas de rutas no cambian).

### `files[]`

| Campo | Tipo | Req. | Significado y reglas |
|---|---|---|---|
| `path` | texto, relativo a `data/` | sí | Formato `items/<id>/<archivo>`; imágenes `.jpg`, audio `.aac`, todo en minúsculas. Sin `/` inicial, sin `\`, sin segmentos `.` o `..`. |
| `role` | `original` \| `edited` \| `audio` | sí | `original`/`edited` solo en documento y foto; `audio` solo en entrevista. PDF no entra en v1. |
| `sha256` | 64 hex minúsculas | sí | Del archivo descomprimido. Tiene que coincidir con `manifest-sha256.txt`. |
| `bytes` | entero 1–1 GiB | sí | Tamaño descomprimido. Tiene que coincidir con los bytes reales. |
| `duration_ms` | entero 1–86 400 000 | solo `audio` | Duración contada por tramas (ver «Audio»). Prohibido en otros roles. |

### `metadata` (ficha Dublin Core simple)

| Campo | Tipo | Documento | Foto | Entrevista | Dublin Core |
|---|---|---|---|---|---|
| `title` (1–500, obligatorio) | texto | sí | sí | sí | `title` |
| `description` (1–5000) | texto | sí | sí | sí | `description` |
| `date` (1–200) | texto libre | sí | sí | sí | `date` |
| `creator` (1–500) | texto | sí | sí | no¹ | `creator` |
| `coverage` (1–500) | texto | sí | sí | sí | `coverage` |
| `language` (`es`, `es-UY`…) | texto | sí | no¹ | sí | `language` |
| `source` (1–500) | texto | sí | sí | no¹ | `source` |
| `subject` (lista 1–100, cada uno 1–200) | lista | sí | sí | sí | `subject` |
| `rights` (1–2000) | texto | sí | sí | sí | `rights` |

¹ El importador ignora estos campos donde no aplican; el exportador no tiene que
escribirlos. `date` admite aproximadas (`1923?`). Los participantes no van en
la ficha: van en `participants` (equivalen a `contributor` como
«Nombre (rol)»).

### `consent` (entrevista)

| Campo | Tipo | Req. | Significado y reglas |
|---|---|---|---|
| `status` | `pending` \| `granted` \| `denied` | sí | Estado del consentimiento. |
| `start_ms` | entero ≥ 0 | sí | Inicio del tramo donde se lee la fórmula (normalmente 0). |
| `end_ms` | entero ≥ 1 | solo `granted` | Fin del tramo. En `pending`/`denied` puede faltar. |
| `marked_later` | bool | sí | `true` si se marcó después, escuchando el tramo entero. Se destaca en Lite/Pro. |
| `formula` | texto 1–2000 | sí | Texto leído: nombre, proyecto y usos previstos. |
| `formula_version` | entero ≥ 1 | sí | Versión de la plantilla en Ajustes. |
| `allow_transcription_service` | bool | sí | Permiso de transcripción externa (AssemblyAI). |
| `allow_cloud_storage` | bool | sí | Permiso de nube (EntropIA-Cloud). |

## Reglas de contenido

- **Cruce manifiesto–BagIt:** cada archivo de `data/`, salvo
  `entropia-package.json`, figura en exactamente un `files[]`. Su sha256
  coincide con `manifest-sha256.txt` y su `bytes` con lo descomprimido.
- **Estructura:** `item.id` y `page_id` únicos en el paquete. Cada página lleva
  exactamente un `original` y como mucho un `edited`; la editada exige su
  original en la misma página.
- **Originales:** un original nunca cambia. Volver a fotografiar crea una página
  nueva con otro `page_id`. El audio nunca cambia después de grabado.
- **Imágenes:** JPEG (`.jpg`), hasta 100 MP (ancho × alto). El importador
  decodifica cada imagen entera: así detecta también un JPEG dañado en el
  medio. Con GPS apagado el JPEG tiene que no traer datos de ubicación; los
  píxeles del original no se tocan.
  El validador de referencia no decodifica: recorre la estructura de
  marcadores y detecta firma, corte y marcadores inválidos. Un daño que solo
  altera coeficientes se ve al decodificar, así que el importador puede dar
  `jpeg_corrupt` en un archivo que el validador acepta. No es una
  contradicción: el importador es la autoridad.
- **Audio:** AAC-LC en ADTS (`.aac`), 48 kHz, mono; conviene 128 kbps.
  `duration_ms` = tramas × 1024 × 1000 / 48000, redondeado al milisegundo. Vale
  `|declarado − contado| ≤ 22 ms`: una trama dura 1024/48000 s = 21,333… ms y
  los 22 ms cubren la trama más el redondeo al milisegundo.
- **Tiempos:** los `ms` se miden sobre la línea de tramas, sin contar pausas.
  En `granted` tiene que cumplirse `0 ≤ start_ms < end_ms ≤ duration_ms`, y
  cada marcador `0 ≤ ms ≤ duration_ms`. Cada segmento de `transcript` cumple
  `0 ≤ start_ms < end_ms ≤ duration_ms + 1 500` (1 500 ms de tolerancia de
  relojes, la misma que el teléfono aplica al guardar), en orden sin solaparse.
- **Revisiones:** cada ítem lleva `revision`. Si en una revisión nueva cambian
  el original de un `page_id` o el sha256 del audio, ese ítem da error
  (`original_changed`, `audio_changed`): los originales y el audio no cambian.
- **Páginas en una revisión nueva:** el documento queda con las páginas de
  la revisión nueva, en su orden. Una página nueva (`page_id` que no estaba)
  se agrega. Una página que falta se quita del documento, pero el importador
  no la borra: la conserva aparte con su original y lo que el escritorio le
  haya sumado, y lo informa en el resumen. La editada de una página puede
  cambiar entre revisiones; su original no (`original_changed`).
- **Revisión anterior:** si el paquete trae un ítem con una `revision`
  menor que la ya importada, el importador lo saltea sin tocar nada y lo
  lista como «revisión anterior a la importada». No es un error y no entra en
  el acuse.
- **Consentimiento y exportación:** la app solo exporta entrevistas `granted`.
  Si un paquete trae una entrevista `pending` o `denied`, el importador salta
  ese ítem, lo lista en el resumen como «sin consentimiento otorgado» y sigue
  con el resto. No es un error.
- **Marca `corte`:** al continuar una grabación tras un corte, el exportador
  conviene que agregue un marcador `{ms: <punto de unión>, text: "corte"}`.
  Es informativo; el importador lo muestra como los demás.
- **Borrados:** en v1 no viajan. Un ítem que estaba en una importación
  anterior y falta en el paquete nuevo se conserva en Lite/Pro y se lista en
  el resumen como «ya no está en el lote». El importador nunca lo borra.

## Límites

| Límite | Valor | Por qué |
|---|---|---|
| Archivo de contenido | 1 GiB (1 073 741 824 B) | Igual que el escritorio (`corpus/ingest.rs:22`). La app lo respeta al capturar. |
| Manifiesto JSON | 10 MiB | Solo texto; se lee entero antes de validar. Cubre decenas de miles de ítems. |
| Cada archivo BagIt (`manifest-sha256.txt`, `tagmanifest-sha256.txt`, `bagit.txt`, `bag-info.txt`) | 10 MiB | Acota memoria; 10 MiB ≈ 95 000 entradas de manifiesto. |
| Entradas del zip | 100 000 | Se cuenta en el final del zip antes de leer el índice. Muy por encima de lo real (1000 páginas × 2 = 2001). |
| Total descomprimido | 100 GiB | Techo Zip64 del importador; más allá se rechaza. Probado 4,8 GB en fase 0. |
| Imagen | 100 MP | Cabe en los 512 MiB con que el escritorio decodifica (3–4 bytes por píxel). |
| Audio | 24 h (`duration_ms` ≤ 86 400 000) | Muy por encima de las 2 h probadas; acota vista previa y transcripción. |

Exportar pide además el espacio libre: unas 2 veces el tamaño del lote más un
margen (zip temporal + copia en destino, fase 0).

## Versionado

- `schema_version` es la versión mayor. El importador rechaza (`paquete`) una
  versión mayor que no conoce, con mensaje claro. Los campos que no conoce los
  ignora, igual que los campos extra de `bag-info.txt`.
- Es cambio rompiente (sube la mayor): quitar o renombrar un campo o regla,
  pedir un campo nuevo obligatorio, endurecer una regla, cambiar el contenedor,
  la huella o la fórmula de `duration_ms`, o dejar de aceptar un formato.
- No rompe (misma mayor): agregar un campo opcional, una regla más laxa o
  aclarar el texto. Cambiar el contrato después obliga a mantener versiones:
  es el riesgo alto de la fase.
- v1 suma `recognized_text` (texto reconocido en el teléfono, en `pages[]` y
  en el ítem `photo`) como campo opcional de esta clase: `schema_version`
  sigue en 1 y los lectores que no lo conocen lo ignoran.
- v1 suma `transcript` (transcripción de la entrevista en el teléfono, a
  nivel de ítem `interview`) como campo opcional de la misma clase:
  `schema_version` sigue en 1 y los lectores que no lo conocen lo ignoran.

## Códigos de error

Alcance **paquete**: no se importa nada y no queda nada escrito.
Alcance **ítem**: ese ítem se rechaza y se lista; el resto se importa. Una
entrevista `pending`/`denied` no es error: se salta y se lista.

| Código | Regla que aplica | Alcance |
|---|---|---|
| `absolute_path` | Ruta absoluta o con `\` / unidad en una entrada del zip | paquete |
| `path_traversal` | Segmento `..` en una entrada del zip | paquete |
| `symlink_entry` | Entrada que es enlace simbólico | paquete |
| `encrypted_entry` | Entrada cifrada | paquete |
| `duplicate_entry` | Nombre de entrada repetido en el zip | paquete |
| `case_collision` | Dos nombres que chocan por mayúsculas o Unicode (NFC + casefold) | paquete |
| `too_many_entries` | Más de 100 000 entradas en el zip | paquete |
| `file_too_large` | Entrada que supera 1 GiB descomprimida | paquete |
| `package_too_large` | Total descomprimido que supera 100 GiB | paquete |
| `manifest_too_large` | `entropia-package.json` que supera 10 MiB | paquete |
| `tag_file_too_large` | Archivo BagIt que supera 10 MiB | paquete |
| `fetch_txt_present` | Existe `fetch.txt` | paquete |
| `missing_tag_file` | Falta `bagit.txt`, `bag-info.txt`, `manifest-sha256.txt` o `tagmanifest-sha256.txt` | paquete |
| `invalid_bagit_declaration` | `bagit.txt` sin sus dos líneas requeridas (`BagIt-Version: 1.0` y `Tag-File-Character-Encoding: UTF-8`) | paquete |
| `checksum_mismatch` | Bytes descomprimidos ≠ sha256 de `manifest-sha256.txt` | paquete: un archivo dañado indica una copia fallida y se vuelve a exportar entero |
| `manifest_sha_mismatch` | `files[].sha256` ≠ `manifest-sha256.txt` para la misma ruta | ítem |
| `byte_count_mismatch` | `files[].bytes` ≠ bytes reales descomprimidos | ítem |
| `payload_oxum_mismatch` | `Payload-Oxum` ≠ bytes y conteo reales de `data/` | paquete |
| `tagmanifest_mismatch` | `tagmanifest-sha256.txt` ≠ sha256 real de los tag files | paquete |
| `invalid_manifest` | `entropia-package.json` no es JSON válido | paquete |
| `schema_violation` | No cumple `package-v1.schema.json` (tipo, enum, patrón, campo obligatorio) | paquete o ítem, según el puntero |
| `future_schema_version` | `schema_version` mayor que la conocida | paquete |
| `missing_file` | `files[]` o el manifiesto referencia un archivo ausente en el zip | paquete |
| `unexpected_entry` | Entrada de archivo fuera de `data/` que no es uno de los cuatro tag files | paquete |
| `unreferenced_file` | Archivo dentro de `data/` (salvo el manifiesto) sin referencia en ningún `files[]` | paquete |
| `duplicate_file_reference` | Misma ruta de `data/` en dos `files[]` | paquete |
| `duplicate_item_id` | `item.id` repetido (se rechazan los ítems implicados) | ítem |
| `duplicate_page_id` | `page_id` repetido (se rechazan los ítems implicados) | ítem |
| `page_two_originals` | Página con dos `original` | ítem |
| `edited_without_original` | `edited` sin su `original` en la misma página | ítem |
| `extension_role_mismatch` | Extensión que no corresponde al rol (PDF incluido: no entra en v1) | ítem |
| `content_extension_mismatch` | Contenido que no coincide con la extensión (firma de los primeros bytes) | ítem |
| `jpeg_truncated` | JPEG cortado (falta el fin o se corta a mitad) | ítem |
| `jpeg_corrupt` | JPEG con cabecera y fin válidos pero dañado en el medio: marcador inválido en los datos, o falla al decodificar (esto último solo lo detecta el importador) | ítem |
| `image_too_large` | Imagen de más de 100 MP | ítem |
| `not_aac_lc` | Audio que no es AAC-LC en ADTS de 48 kHz mono | ítem |
| `duration_mismatch` | `duration_ms` con `|declarado − contado| > 22 ms` | ítem |
| `consent_out_of_bounds` | En `granted`: falta `end_ms` o no cumple `0 ≤ start_ms < end_ms ≤ duration_ms` | ítem |
| `marker_out_of_bounds` | Marcador con `ms` fuera de `0 ≤ ms ≤ duration_ms` | ítem |
| `transcript_invalid` | `transcript` con segmentos desordenados o solapados, texto vacío o muy largo, `speaker` que no corresponde con `diarized`, o `models` vacíos o mal formados | ítem |
| `transcript_out_of_bounds` | Segmento de `transcript` con `end_ms ≤ start_ms` o fuera de `0 ≤ start_ms < end_ms ≤ duration_ms + 1 500` | ítem |
| `revision_content_conflict` | Misma `revision` con distinto contenido (importador) | ítem |
| `original_changed` | Cambió el original de un `page_id` entre revisiones (importador) | ítem |
| `audio_changed` | Cambió el sha256 del audio entre revisiones (importador) | ítem |

## Precedencia de códigos

Un paquete puede romper varias reglas a la vez. El validador lista todos los
errores, pero cada ítem informa un código principal: el primero en el orden
de validación, con la regla más específica primero. En particular,
`extension_role_mismatch` gana a `schema_violation` en `files[].path`: una
ruta con extensión que no corresponde al rol se informa como
`extension_role_mismatch`, aunque también rompa el patrón del schema.

Dos ejemplos inválidos arrastran errores de consecuencia documentados en
`expected.json`: `encrypted` deja la entrada ilegible y por eso también
fallan `checksum_mismatch` y `payload_oxum_mismatch`; `unicode-collision`
usa nombres que no pueden ser referencias válidas del schema, así que viajan
como archivos extra y además se informan como `unreferenced_file`. La
cascada es esperada: el código esperado sigue siendo el primero.

## Reglas fuera del schema

El schema valida formas por campo y qué lleva cada `type`. Todo esto lo valida
el importador/validador, no el schema:

- Unicidad: `item.id` y `page_id` únicos en el paquete; una ruta de `data/` en
  un solo `files[]`.
- Cruce con BagIt: `files[].sha256` y `bytes` contra `manifest-sha256.txt` y
  los bytes reales; `Payload-Oxum`; `tagmanifest-sha256.txt`; ausencia de
  `fetch.txt`.
- Estructura: exactamente un `original` por página, `edited` exige `original`,
  entrevista con exactamente un `audio`.
- Formatos: JPEG decodificado entero ≤ 100 MP; audio AAC-LC ADTS 48 kHz mono;
  `duration_ms` contra las tramas con `|declarado − contado| ≤ 22 ms`.
- Tiempos: tramo de consentimiento y marcadores dentro del audio; segmentos
  de `transcript` en orden sin solaparse dentro del audio + 1 500 ms, con
  `speaker` coherente con `diarized` (`transcript_invalid` / `transcript_out_of_bounds`)
  y `text` de 1–5 000 caracteres contados tras recortar los blancos de los bordes
  (como guarda el teléfono).
- Zip: rutas, enlaces, cifrado, duplicados, choques de mayúsculas/Unicode,
  topes de entradas y tamaños, espacio libre.
- Versión futura (`schema_version` mayor) y combinación de revisiones.
- Salto de entrevistas `pending`/`denied` (no es error).

## Acuse de recibo

Lo calcula Lite/Pro al terminar una importación, y la app calcula el que espera para el paquete que exportó. Si coinciden, todo lo exportado llegó.

1. Tomar los pares `item.id` y `revision` de los ítems del paquete que, al terminar la importación, están en Lite/Pro en esa misma revisión: los importados ahora y los que ya estaban con la misma `revision` y el mismo digest (en la app: los exportados en ese paquete).
2. Ordenarlos por `item.id`, comparando bytes UTF-8.
3. Escribir una línea por par, `<item.id>:<revision>\n`, con la revisión en decimal y sin ceros a la izquierda.
4. Calcular el sha256 de esas líneas concatenadas.
5. El acuse son los primeros 8 caracteres hexadecimales, en minúscula.

Vector de prueba: los pares `a`/1 y `b`/2 dan las líneas `a:1\n` y `b:2\n`, y el acuse `6408fdc5`.

No entran en la lista de Lite/Pro los ítems salteados (una entrevista sin `granted`, una revisión anterior a la importada) ni los rechazados. Por eso, si se exportó algo que no llegó en esa revisión, el acuse no coincide.

Cada ejemplo válido de `spec/examples/expected.json` trae su acuse (`ack`) y el digest de cada ítem (`digests`); `spec/tools/item-digest.py` los calcula para cualquier paquete.

## Digest del ítem

El digest identifica el contenido de un ítem en una revisión. Lo calcula el
importador para decidir si una misma `revision` cambió de contenido.

1. Tomar del ítem solo los campos que define esta spec y descartar los
   demás (los campos que no conoce el importador no forman parte del
   contenido):
   - `id`, `revision`, `type`, `captured_at`;
   - `metadata`, con sus nueve campos de Dublin Core;
   - documento: `pages`, en su orden, cada una con `page_id` y `files`;
   - foto y entrevista: `files`;
   - entrevista: `participants` en su orden, `consent` con sus ocho
     campos, y `markers` ordenados por `ms` y después por `text` (bytes
     UTF-8). Si `participants` o `markers` faltan, valen `[]`.
2. De cada archivo tomar solo `role`, `sha256`, `bytes` y `duration_ms` (si
   existe). **`path` no entra**: la app puede renumerar los nombres al
   reordenar páginas sin cambiar el contenido. Dentro de cada lista `files`,
   ordenar por `role`.
- **`recognized_text` no entra en el digest aunque esta spec lo define**: el
  texto se puede reconocer después de exportar sin subir la `revision`, así
  que no tiene que crear un `revision_content_conflict`.
- **`transcript` tampoco entra en el digest aunque esta spec lo define**: se
  puede transcribir después de exportar sin subir la `revision`, así que no
  tiene que crear un `revision_content_conflict`.
3. Serializar el resultado como JSON canónico (RFC 8785, JCS): claves
   ordenadas, sin espacios, UTF-8 sin escapar lo que no sea ASCII. Para los
   tipos de este schema (texto, enteros, booleanos, sin decimales) equivale a
   `json.dumps(obj, sort_keys=True, separators=(",", ":"), ensure_ascii=False)`.
4. El digest es el sha256 en hexadecimal minúscula (64 caracteres) de esos
   bytes.

Dos ítems con el mismo `id` y la misma `revision` y distinto digest son un
`revision_content_conflict`. La implementación de referencia está en
`spec/tools/item-digest.py`.

Vector de prueba. Para el ítem

```json
{"id":"v1","revision":1,"type":"photo","captured_at":"2026-11-23T10:20:00-03:00",
 "metadata":{"title":"Ñandú","subject":["b","a"]},
 "files":[{"path":"items/v1/photo.jpg","role":"original",
           "sha256":"0000000000000000000000000000000000000000000000000000000000000000",
           "bytes":1,"extra":true}],
 "unknown":"ignored"}
```

la forma canónica es

```text
{"captured_at":"2026-11-23T10:20:00-03:00","files":[{"bytes":1,"role":"original","sha256":"0000000000000000000000000000000000000000000000000000000000000000"}],"id":"v1","metadata":{"subject":["b","a"],"title":"Ñandú"},"revision":1,"type":"photo"}
```

y el digest `a40ce8e0b58f8552d95dfdfe9e3ae5e011236587a142a784a06fdcf645da439d`.
`subject` conserva su orden: es una lista de datos, no un conjunto.

## Cómo comparar paquetes

No byte a byte: cambian ids, fechas y metadatos del zip. Se comparan el árbol
descomprimido y el manifiesto normalizado:

1. Descomprimir los dos paquetes. Comparar el conjunto de rutas relativas
   (sin `bag-info.txt`, que trae fecha) y el tamaño de cada archivo.
2. Normalizar el manifiesto: ordenar `items` por `id`, `pages` NO (su orden es
   dato), `markers` por `ms`; sustituir `batch.id`, `item.id`, `page_id`,
   `sha256`, `app.version`, `captured_at`, `created_at` y metadatos del zip por
   marcadores posicionales.
3. Comparar lo normalizado: estructura, ficha, consentimiento, permisos,
   marcadores y roles. Los valores sustituidos se verifican aparte: cada
   `files[].sha256` tiene que ser el sha256 real del archivo.
4. Dos paquetes son iguales si coinciden árbol, manifiesto normalizado y cruce
   de checksums. La huella (`manifest-sha256.txt`) solo coincide si también
   coinciden ids y orden de líneas: sirve para confirmar el paquete exacto,
   no para comparar contenido.

## Ejemplo completo

Manifiesto de un lote con un documento de dos páginas (una editada) y una
entrevista `granted` con marcadores. Los sha256 son ilustrativos (64 hex).
`duration_ms` 3 827 008 = 179 391 tramas × 1024 × 1000 / 48000 exactos.

```json
{
  "schema_version": 1,
  "app": { "version": "0.1.0" },
  "batch": {
    "id": "caja12",
    "name": "Archivo General, caja 12",
    "created_at": "2026-11-23T10:15:00-03:00"
  },
  "items": [
    {
      "id": "7f3c9a01",
      "revision": 3,
      "type": "document",
      "captured_at": "2026-11-23T10:20:00-03:00",
      "metadata": {
        "title": "Carta de 1923",
        "date": "1923?",
        "source": "AGN, caja 12, legajo 3, f. 14-15",
        "subject": ["puerto", "comercio"]
      },
      "pages": [
        {
          "page_id": "p1a2b3c4",
          "files": [
            {
              "path": "items/7f3c9a01/page-001.jpg",
              "role": "original",
              "sha256": "9f2c4a7d1e5b4c6a8f0d3e5c7a9b1d4f6e8a0c2e4f6a8b0d2e4f6a8b0c2d4e6f",
              "bytes": 4210331
            },
            {
              "path": "items/7f3c9a01/page-001-edited.jpg",
              "role": "edited",
              "sha256": "1a2b3c4d5e6f708192a3b4c5d6e7f8091a2b3c4d5e6f708192a3b4c5d6e7f809",
              "bytes": 2104110
            }
          ]
        },
        {
          "page_id": "p3c4d5e6",
          "files": [
            {
              "path": "items/7f3c9a01/page-002.jpg",
              "role": "original",
              "sha256": "2b3c4d5e6f708192a3b4c5d6e7f8091a2b3c4d5e6f708192a3b4c5d6e7f8091a",
              "bytes": 4188012
            }
          ]
        }
      ]
    },
    {
      "id": "a91e44f2",
      "revision": 1,
      "type": "interview",
      "captured_at": "2026-11-23T11:05:00-03:00",
      "metadata": {
        "title": "Entrevista a J. G.",
        "language": "es",
        "coverage": "Montevideo"
      },
      "participants": [
        { "name": "Ana Pérez", "role": "interviewer" },
        { "name": "Juan Gómez", "role": "interviewee" }
      ],
      "files": [
        {
          "path": "items/a91e44f2/interview.aac",
          "role": "audio",
          "sha256": "3c4d5e6f708192a3b4c5d6e7f8091a2b3c4d5e6f708192a3b4c5d6e7f8091a2b",
          "bytes": 62481234,
          "duration_ms": 3827008
        }
      ],
      "consent": {
        "status": "granted",
        "start_ms": 0,
        "end_ms": 48200,
        "marked_later": false,
        "formula": "Soy Ana Pérez, del proyecto Puerto e inmigración. ¿Aceptás que grabe esta entrevista y que usemos el audio para investigación, con transcripción local y sin subirlo a la nube?",
        "formula_version": 2,
        "allow_transcription_service": false,
        "allow_cloud_storage": true
      },
      "markers": [
        { "ms": 612000, "text": "habla del puerto" },
        { "ms": 1800000, "text": "corte" }
      ]
    }
  ]
}
```
