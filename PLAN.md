# Plan: EntropIA App, captura de documentos y entrevistas

EntropIA App es una app de campo para Android. Sirve para fotografiar documentos y objetos y para grabar entrevistas, con su ficha de datos, sin internet ni cuenta. Al terminar, el usuario exporta un **paquete** (un `.zip`) y lo importa en EntropIA Lite o Pro, donde se hacen el OCR y la transcripción como hoy.

## Decisiones tomadas

| Tema | Decisión |
|---|---|
| Plataforma | Android primero. iOS en una etapa posterior. |
| Traspaso a Lite/Pro | Paquete de archivo: la app exporta un `.zip` con manifiesto y Lite/Pro lo importa. Viaja por cable, Drive, mensajería o lo que el usuario elija. |
| Qué hace el teléfono | Captura y edición básica: recortar, enderezar, rotar, varias páginas por documento y ficha de datos. El OCR y la transcripción quedan en Lite/Pro. |
| Consentimiento | Oral, al inicio de la grabación: la app guía la fórmula y marca ese tramo del audio. |
| Conexión | Ninguna. Todo funciona sin internet, y nada sale del teléfono sin que el usuario lo pida (tampoco por el backup automático de Android). |

Decisiones técnicas de este plan, explicadas más abajo:

| Tema | Decisión |
|---|---|
| Paquete | Zip con estructura BagIt, manifiesto JSON con claves en inglés, versión, checksums y reglas de estructura. Es el contrato entre la app y Lite/Pro. |
| Fotos | JPEG, tomadas con la cámara dentro de la app, hasta 100 megapíxeles. El original conserva sus píxeles sin tocar; la ubicación se quita salvo que el GPS esté prendido. |
| Audio | Un solo archivo por entrevista, que nunca cambia después de grabado: AAC-LC en ADTS (`.aac`), a confirmar en la fase 0. Sobrevive a un cierre inesperado. |
| Consentimiento | Estado explícito: `granted`, `denied` o `pending`. Solo viaja `granted`. Dos permisos aparte, transcripción externa (AssemblyAI) y nube (EntropIA-Cloud), que se controlan donde sale el audio. |
| Ficha en Lite/Pro | Título en `items.title`, campos simples como texto editable y la ficha completa en una clave reservada que el escritorio cuida desde la base, no desde la copia en memoria de la interfaz. |
| Identidad | Los ids del escritorio se derivan de los del teléfono, así son iguales en todas las PCs. Cada página tiene su propio id. Una revisión nueva se combina sin pisar lo corregido en el escritorio. |
| Importación | Archivos primero, escritos y forzados a disco; filas después, con chequeo de revisión. Una recuperación propia, en cada arranque, deshace lo que quedó a medias. |
| Borrado en el teléfono | Solo con el acuse de recibo completo que muestra Lite/Pro. |

## Cómo funciona

1. El usuario crea un **lote**, por ejemplo «Archivo General, caja 12».
2. Dentro del lote captura documentos de varias páginas, fotos y entrevistas, cada uno con su ficha.
3. Exporta el lote como paquete y lo pasa a la PC.
4. En Lite/Pro usa «Importar paquete de EntropIA App». Ve un resumen con la huella del paquete (la misma que muestra el teléfono) y elige la colección.
5. El lote entra como ítems con sus páginas, audios, fichas y consentimientos. Lite/Pro hace el OCR y la transcripción como con cualquier archivo.
6. Al terminar, Lite/Pro muestra un **acuse de recibo**: un código corto. Si coincide con el que espera el teléfono, todo llegó y el usuario puede borrar el lote del teléfono.

## Punto de partida

| Hecho | Evidencia |
|---|---|
| El repo de la app está vacío: solo `LICENSE` (MIT), `README.md` y este plan. | `EntropIA-App/` |
| El escritorio usa Tauri 2, Svelte 5, Vite, pnpm y turbo. Tauri 2 también compila para Android e iOS. | `EntropIA-Pro-Lite/apps/desktop/package.json`, `src-tauri/Cargo.toml` |
| Lite/Pro clasifica los archivos solo por extensión: `png`, `jpg`, `jpeg`, `webp`, `tiff`, `tif`, `pdf`, y en audio `wav`, `mp3`, `flac`, `m4a`, `aac`, `ogg`, `opus`. No acepta HEIC. | `apps/desktop/src/lib/file-import.ts:7-9`, `src-tauri/src/corpus/ingest.rs:46-55` |
| Lite/Pro decodifica AAC-LC en ADTS: Symphonia 0.6.1 registra su lector ADTS con la función `aac`, incluida en `all`, y el escritorio usa ese detector de formatos. | `symphonia-0.6.1/src/lib.rs:264-265`, `src-tauri/Cargo.toml:110`, `src-tauri/src/audio_preview.rs:83`, `transcription/audio.rs:115` |
| Lite/Pro importa archivos sueltos, colecciones (`collection-import.ts`) e Internet Archive (`internet-archive-import.ts`), y exporta en varios formatos. No importa paquetes de captura. | `apps/desktop/src/lib/` |
| La librería para leer zip es opcional y hoy solo entra en Pro. | `src-tauri/Cargo.toml:79`, `:251` |
| Los duplicados se detectan dentro de la misma colección, por la ruta original en la PC, el tamaño y la fecha del archivo. No por contenido. | `corpus/ingest.rs:266-281` |
| La ruta original (`originalPath`) se guarda con la ruta real del archivo, y de su carpeta sale el grupo en que se lista la colección. | `corpus/ingest.rs:331-345`, `packages/store/src/migrations/0031_items_source_directory.sql` |
| Si falla una importación, el import de hoy borra la carpeta entera del ítem. | `corpus/ingest.rs:478-481` |
| Cada archivo importado puede pesar hasta 1 GiB. | `corpus/ingest.rs:22` |
| El título es una columna propia (`items.title`), de hasta 500 caracteres. | `corpus/ingest.rs:561`, `corpus/commands.rs:20` |
| `update_item` acepta la fecha de actualización esperada y da `RevisionConflict` si el ítem cambió. | `corpus/commands.rs:35`, `:595-600` |
| Las páginas se ordenan con `sort_index`; el import de PDF escribe página − 1. | `corpus/ingest.rs:680` |
| Una imagen editada se guarda como `<stem>_vN.<ext>` junto al original, y `assets.path` apunta a la editada. El visor busca las versiones en el disco local. | `src-tauri/src/image_versions.rs:3-9`, `image_edit.rs` |
| Un asset que es padre de otro queda oculto en el visor, y una imagen padre no queda excluida del OCR. | `apps/desktop/src/lib/asset-visibility.ts:31-40`, `processing/eligibility.rs:296-322` |
| Si un asset ya tiene OCR, no se vuelve a ofrecer, aunque haya cambiado la imagen. | `processing/eligibility.rs:321` |
| Las imágenes se decodifican enteras, con el límite por defecto de la librería: 512 MiB por imagen. | `image-0.25.10/src/io/limits.rs:54` |
| El editor de metadatos convierte cada valor en texto (`String(value)`) y solo preserva dos claves reservadas: `__entropia_file_metadata` y `__entropia_web_capture`. Las vuelve a escribir desde su copia en memoria y guarda sin chequeo de revisión. | `apps/desktop/src/lib/item-metadata.ts:3`, `:10`, `:111`, `:127`, `:179`; `lib/corpus.ts:31` |
| El barrido de carpetas huérfanas de `assets/` corre una sola vez por archivo, no en cada arranque. | `src-tauri/src/asset_sweep.rs:1` |
| Hay una transcripción por archivo (`UNIQUE (asset_id)`). | `SQLite.md:293` |
| La transcripción ya etiqueta hablantes «Entrevistador» y «Entrevistado», pero puede devolverlos sin rol. | `transcription/assemblyai/payloads.rs:60`, `assemblyai/mod.rs:657-658` |
| Una sola función sube audio a AssemblyAI. La llaman cuatro caminos: el modo `assemblyai` y las vueltas a la nube del modo automático, también cuando el motor local falla a mitad de camino. Sube el archivo entero. | `transcription/mod.rs:631`, `:688`, `:722`, `:750`, `:773`; `assemblyai/mod.rs:162-168` |
| Cada pedido a AssemblyAI, la subida incluida, se corta a los 120 segundos; la espera del resultado, a los 30 minutos. | `transcription/assemblyai/config.rs:32-40` |
| La transcripción local junta todas las muestras del audio en memoria; faster-whisper se corta a los 30 minutos de proceso. | `transcription/audio.rs`, `transcription/engine.rs:28` |
| La vista previa escribe el audio como WAV en la caché, y la interfaz lee ese WAV entero. | `src-tauri/src/audio_preview.rs`, `apps/desktop/src/lib/file-import.ts:303-306` |
| Con EntropIA-Cloud, `items`, `assets` y `transcriptions` viajan al servidor, y el archivo de cada asset (el de `assets.path`) se sube a `/v1/blobs/{sha256}`. | `SQLite.md:385`, `sync/http.rs:1365`, `sync/blobs.rs` |
| No hay campos de entrevista ni un esquema archivístico como Dublin Core. | búsqueda en `src-tauri/src` |

## Stack propuesto

- **App:** Tauri 2 + Svelte 5 + TypeScript + Vite + pnpm, igual que el escritorio. Rust para la base local, los checksums y el paquete. Kotlin para lo nativo de Android: cámara, grabación en un servicio en primer plano y exportación.
- **Archivos grandes por ruta, no por el puente:** fotos y audios se escriben a disco desde el lado nativo o Rust. La interfaz recibe rutas y miniaturas, nunca los bytes.
- **Datos locales:** SQLite en el almacenamiento privado de la app. Las capturas no aparecen en la galería.
- **Sin backup automático:** `android:allowBackup="false"` y reglas de extracción de datos que excluyen todo, para que fichas y grabaciones no salgan del teléfono por el backup de Google ni por una migración de dispositivo.
- **Código compartido con el escritorio:** ninguno al principio. Se comparte el **formato** del paquete: especificación, JSON Schema y paquetes de ejemplo. Cada repo lo implementa y lo prueba contra esos ejemplos.

Estructura del repo:

```text
EntropIA-App/
  apps/mobile/                       app Tauri 2 + Svelte 5
    src/                             interfaz
    src-tauri/                       Rust: lotes, base local, paquete, sha256
  plugins/tauri-plugin-capture/      plugin propio: Rust + Kotlin (cámara, grabación, exportación)
  spec/
    package-v1.md                    especificación
    package-v1.schema.json           JSON Schema del manifiesto
    examples/                        paquetes válidos e inválidos para probar los dos lados
```

## Formato del paquete (contrato v1)

Es el contrato entre la app y Lite/Pro. Lleva versión y pruebas en los dos repos. Sus claves y valores van en inglés, como todo artefacto técnico.

- **Contenedor:** un zip con estructura **BagIt** (RFC 8493), el estándar de archivos para empaquetar con checksums:
  - `manifest-sha256.txt`: una línea `<sha256>  data/<ruta>` por cada archivo del contenido, incluido `data/entropia-package.json`;
  - `tagmanifest-sha256.txt`: sha256 de `bagit.txt`, `bag-info.txt` y `manifest-sha256.txt`;
  - `bag-info.txt` con `Payload-Oxum`: bytes totales y cantidad de archivos del contenido;
  - sin `fetch.txt`: el paquete trae todos sus archivos.
- **Zip:** fotos y audios en modo *store*, porque ya están comprimidos. Zip64 en los dos lados, para paquetes de más de 4 GiB.
- **Nombre:** `<lote>.entropia.zip`. Sigue siendo un zip que cualquier sistema abre.
- **Huella:** los primeros 8 caracteres del sha256 de `manifest-sha256.txt`. La app y Lite/Pro la muestran, así el usuario confirma que importó el paquete correcto.
- **Manifiesto:** `data/entropia-package.json`, validado por `package-v1.schema.json`.
- **Versionado:** `schema_version` entero. Lite/Pro rechaza una versión mayor que no conoce con un mensaje claro, e ignora los campos extra.

Reglas del contenido:

- **Rutas:** `files[].path` es relativa a `data/`. En `manifest-sha256.txt` la misma ruta aparece con el prefijo: `items/7f3c…/page-001.jpg` es `data/items/7f3c…/page-001.jpg`.
- **Cruce:** cada archivo de `data/`, salvo el manifiesto, figura en exactamente un `files[]`. Su sha256 coincide con el de `manifest-sha256.txt`. Su tamaño (`bytes`) coincide con los bytes que realmente se descomprimen: el manifiesto de BagIt no lleva tamaños.
- **Estructura de cada ítem:**
  - `item.id` único dentro del paquete;
  - documento: una lista ordenada de páginas, cada una con su `page_id` (que no cambia aunque la página se mueva), exactamente un `original` y como mucho un `edited`;
  - foto: un `original` y como mucho un `edited`;
  - entrevista: exactamente un `audio`.
- **Originales:** un original nunca cambia. Volver a fotografiar una página crea una página nueva, con otro `page_id`.
- **Imágenes:** JPEG (`.jpg`), hasta 100 megapíxeles. Con 3 o 4 bytes por píxel, cabe en el límite de 512 MiB con que el escritorio decodifica.
- **Audio:** AAC-LC en ADTS (`.aac`), el perfil que decodifica el escritorio, a confirmar en la fase 0. Nunca cambia después de grabado.
- **Duración:** `duration_ms` se calcula igual en los dos lados, contando las tramas del archivo (1024 muestras por trama), y se redondea al milisegundo. Se acepta una diferencia de hasta una trama (unos 21 ms a 48 kHz).
- **Tiempos:** los `ms` se miden sobre esa misma línea de tramas, sin contar las pausas. En una entrevista `granted`, el tramo de consentimiento cumple `0 ≤ start_ms < end_ms ≤ duration_ms`. Cada marcador cae dentro del audio. Una entrevista `pending` o `denied` puede no tener `end_ms`.
- **Límites:** los mismos que el escritorio, empezando por 1 GiB por archivo. La app los respeta al capturar, no recién al exportar.
- **Revisiones:** cada ítem lleva `revision`, un entero que la app sube con cualquier cambio: ficha, páginas, orden, consentimiento o marcadores.
- **Consentimiento:** cada entrevista lleva `consent.status`. La app solo exporta `granted`.

```text
lote-caja-12.entropia.zip
  bagit.txt
  bag-info.txt
  manifest-sha256.txt
  tagmanifest-sha256.txt
  data/
    entropia-package.json
    items/
      7f3c…/page-001.jpg
      7f3c…/page-001-edited.jpg
      7f3c…/page-002.jpg
      a91e…/interview.aac
```

```json
{
  "schema_version": 1,
  "app": { "version": "0.1.0" },
  "batch": { "id": "…", "name": "Archivo General, caja 12", "created_at": "2026-11-23T10:15:00-03:00" },
  "items": [
    {
      "id": "7f3c…",
      "revision": 3,
      "type": "document",
      "captured_at": "2026-11-23T10:20:00-03:00",
      "metadata": { "title": "Carta de …", "date": "1923?", "source": "AGN, caja 12, legajo 3, f. 14-15", "subject": ["puerto", "comercio"] },
      "pages": [
        {
          "page_id": "p-1a2b…",
          "files": [
            { "path": "items/7f3c…/page-001.jpg", "role": "original", "sha256": "…", "bytes": 4210331 },
            { "path": "items/7f3c…/page-001-edited.jpg", "role": "edited", "sha256": "…", "bytes": 2104110 }
          ]
        },
        {
          "page_id": "p-3c4d…",
          "files": [ { "path": "items/7f3c…/page-002.jpg", "role": "original", "sha256": "…", "bytes": 4188012 } ]
        }
      ]
    },
    {
      "id": "a91e…",
      "revision": 1,
      "type": "interview",
      "captured_at": "2026-11-23T11:05:00-03:00",
      "metadata": { "title": "Entrevista a …", "language": "es", "coverage": "Montevideo" },
      "participants": [ { "name": "…", "role": "interviewer" }, { "name": "…", "role": "interviewee" } ],
      "files": [ { "path": "items/a91e…/interview.aac", "role": "audio", "sha256": "…", "bytes": 61234567, "duration_ms": 3827000 } ],
      "consent": {
        "status": "granted", "start_ms": 0, "end_ms": 48200,
        "marked_later": false, "formula": "…", "formula_version": 2,
        "allow_transcription_service": false, "allow_cloud_storage": true
      },
      "markers": [ { "ms": 612000, "text": "habla del puerto" } ]
    }
  ]
}
```

En el ejemplo, el orden de `pages` es el orden de las páginas. La página 2 no tiene versión editada: entonces solo viaja el original. El audio (61 MB a 128 kbps) dura unos 64 minutos.

## Ficha de datos

En el manifiesto, los campos simples siguen Dublin Core, para que el paquete sea legible fuera de EntropIA. Los participantes van aparte (`participants`), con nombre y rol. En Dublin Core equivalen a `contributor` con el texto «Nombre (rol)».

| Campo | Documento | Foto | Entrevista | Dublin Core |
|---|---|---|---|---|
| Título (hasta 500 caracteres) | sí | sí | sí | `title` |
| Descripción | sí | sí | sí | `description` |
| Fecha (admite aproximada) | sí | sí | sí | `date` |
| Autor o creador | sí | sí | — | `creator` |
| Participantes: entrevistador/a, entrevistado/a (o seudónimo) | — | — | sí | `contributor` |
| Lugar | sí | sí | sí | `coverage` |
| Idioma | sí | — | sí | `language` |
| Procedencia: archivo, fondo, caja, legajo, folio | sí | sí | — | `source` |
| Temas y etiquetas | sí | sí | sí | `subject` |
| Derechos y restricciones | sí | sí | sí | `rights` |

Cómo queda en Lite/Pro:

- **Título:** va a `items.title`, no a la ficha.
- **Campos simples:** van a `items.metadata` como texto editable, con nombres legibles («Fecha», «Lugar», «Procedencia»…). Las listas (temas, participantes) entran como una sola línea: «Ana Pérez (entrevistadora); Juan Gómez (entrevistado)».
- **Todo lo estructurado** va en una clave reservada nueva, `__entropia_app_capture`:
  - la ficha completa y los participantes;
  - el consentimiento y los marcadores;
  - el mapa de `page_id` a asset;
  - la huella del paquete y los datos de captura;
  - la revisión importada y una copia de los valores importados, para combinar revisiones futuras.
- **Cómo se cuida esa clave:** el editor de hoy vuelve a escribir las claves reservadas desde su copia en memoria y guarda sin chequeo de revisión. Hay que cambiar dos cosas:
  - al guardar la ficha, el escritorio toma las claves reservadas de la base, en la misma transacción, y no de lo que manda la interfaz;
  - la interfaz manda la fecha de actualización esperada (`expectedUpdatedAt`).
  
  Así una edición de la ficha no puede deshacer un cambio de consentimiento que llegó por una importación o por el sync.

En el teléfono:

- Fecha, hora y zona horaria de la captura se guardan solas.
- La ubicación GPS viene **apagada**. Con el GPS apagado, la app no escribe la ubicación en las fotos, y quita los datos de ubicación de cualquier imagen que la traiga. Los píxeles del original no se tocan.
- En Ajustes se cargan valores por defecto (nombre del investigador, proyecto, archivo) para no escribirlos cada vez.

## Consentimiento oral

Cada entrevista tiene un estado de consentimiento: `pending`, `granted` o `denied`, y dos permisos aparte: transcripción con un servicio externo (`allow_transcription_service`, hoy AssemblyAI) y guardado en la nube (`allow_cloud_storage`, EntropIA-Cloud).

1. **Fórmula:** antes de grabar, la app la muestra. Es una plantilla editable en Ajustes, con el nombre de la persona, el proyecto y los usos previstos. Pregunta por los dos permisos por separado.
2. **Grabación:** empieza en estado `pending`. La persona que entrevista lee la fórmula y la persona entrevistada responde.
3. **«Consentimiento registrado»:** el estado pasa a `granted`, la app marca el fin del tramo (`end_ms`) y la entrevista sigue sin cortar. Quedan registrados los dos permisos.
4. **«No consiente»:** la grabación se detiene y el estado pasa a `denied`. La app pide confirmar el borrado. Si no se confirma o la app se cierra, el audio queda bloqueado: no se puede exportar, y al volver a abrir la app pide borrarlo.
5. **Cierre inesperado:**
   - la grabación recuperada conserva su estado;
   - en `pending`, el usuario puede marcar el consentimiento después (pasa a `granted`, con `marked_later: true`), pero solo escuchando el tramo entero; la app guarda quién lo marcó y cuándo. También puede borrar la grabación;
   - en `granted`, si el corte se llevó el tramo (`end_ms` queda más allá de lo recuperado), vuelve a `pending`;
   - los marcadores que caigan fuera del audio recuperado se descartan, con aviso.
6. **Solo viaja `granted`:** la app solo exporta entrevistas con `granted`. Lite/Pro también lo controla: si un paquete trae una entrevista sin `granted`, esa entrevista no se importa y aparece en el resumen como «sin consentimiento otorgado»; el resto del paquete se importa.
7. **Transcripción externa:** se controla en la única función que sube audio a AssemblyAI (`transcription/mod.rs:631`). Así quedan cubiertos los cuatro caminos que la llaman, en Lite y en Pro: el modo `assemblyai` y las vueltas del modo automático, también cuando el motor local falla a mitad de camino. Sin permiso, la transcripción usa solo el motor local; si no hay, queda pendiente con un mensaje claro.
8. **Nube:** sin `allow_cloud_storage`, el sync no sube ese ítem: ni sus filas (ítem, assets, transcripción y lo que cuelga de él) ni sus archivos. Es un cambio en el motor de sync. Hasta que exista, Lite/Pro no importa esas entrevistas en un archivo sincronizado, y no deja activar el sync en un archivo que las tenga.
9. **Cambios de consentimiento en una revisión nueva:** si el cambio es más restrictivo, se aplica enseguida. Si lo amplía, el usuario tiene que confirmarlo en el resumen de la importación. Los checksums prueban que el paquete está entero, no quién lo hizo.
10. **En el ítem:** el tramo, la fórmula, su versión, los permisos y `marked_later` viajan en el paquete. Lite/Pro los muestran en el resumen y en el ítem; `marked_later` se destaca.

## Fases

El orden baja el riesgo: primero se prueba lo más incierto (grabar horas en Android y elegir formatos), después se fija el contrato, y recién entonces se construyen los dos lados.

### Fase 0: prueba técnica

Una app mínima en el teléfono del equipo, para medir antes de diseñar. Tiene que demostrar:

- [ ] Una app Tauri 2 compilada desde Linux corre en ese teléfono.
- [ ] Grabación de 2 horas con la pantalla apagada, sin cortes, con un servicio en primer plano, en AAC-LC. Medir batería y tamaño.
- [ ] **Corte a mitad de grabación:** si la app se cierra, se recupera lo grabado hasta el corte.
  - Al recuperar, la app recorre el archivo y lo corta en la última trama completa; una trama a medias se descarta.
  - Medir la pérdida máxima.
  - Al reanudar, la continuación se agrega a ese mismo archivo (en ADTS, unir tramas completas basta).
  - Verificar que el archivo unido se reproduce entero en Lite y en Pro, también después de la unión, que `duration_ms` coincide en los dos lados, y que los marcadores caen en su lugar.
  - Candidatos: AAC-LC en ADTS (`.aac`) y Opus en Ogg. Un `.m4a` sin cerrar no se puede reproducir sin herramientas de reparación, así que queda descartado para grabar.
- [ ] **Cámara:** comparar CameraX dentro de la app, la cámara del sistema y el escáner de documentos de ML Kit. Criterios:
  - funciona sin red desde el primer uso;
  - entrega el original sin procesar;
  - guarda en JPEG, no en HEIC;
  - controla los datos de ubicación;
  - resolución y peso por foto: fijar un tope por defecto, dentro de los 100 megapíxeles del contrato.
- [ ] Generar en el teléfono un zip de más de 4 GiB (Zip64), con el sha256 de cada archivo, sin que crezca la memoria.
- [ ] Compartir ese zip con la hoja de compartir de Android y guardarlo en una carpeta elegida por el usuario. Medir el espacio extra que pide exportar.
- [ ] El backup automático no se lleva nada (probar con `adb shell bmgr`).

Resultado: una nota corta con las medidas y las decisiones de formato de audio, cámara y resolución. Esas decisiones entran en la fase 1.

### Fase 1: formato del paquete v1

Repo: `EntropIA-App/spec/`. La parte de imágenes y ficha se puede ir escribiendo durante la fase 0; el contrato se cierra cuando termina la fase 0.

- [ ] `package-v1.md`: estructura, campos, reglas y ejemplos.
- [ ] `package-v1.schema.json`.
- [ ] Paquetes de ejemplo válidos:
  - un documento de varias páginas, con una página editada y otra sin editar;
  - una foto;
  - una entrevista con consentimiento `granted` y marcadores;
  - un paquete mixto con una entrevista `pending` sin `end_ms`: se importa todo salvo esa entrevista;
  - una revisión 2 del documento: páginas reordenadas, una página nueva, una que ya no está y una edición nueva.
- [ ] Paquetes de ejemplo inválidos, cada uno con el error que tiene que dar:
  - checksum mal; sha256 de `files[]` distinto del de `manifest-sha256.txt`; tamaño declarado distinto de los bytes reales; `Payload-Oxum` mal;
  - versión futura;
  - extensión no permitida para su rol; contenido que no coincide con la extensión; audio que no es AAC-LC;
  - JPEG cortado; JPEG dañado en el medio, con cabecera y marca de fin válidas; imagen de más de 100 megapíxeles;
  - ruta con `..`, ruta absoluta o enlace simbólico;
  - entrada cifrada o duplicada, o dos nombres que chocan por mayúsculas o por Unicode;
  - archivo sin referenciar, o referencia a un archivo que no está;
  - `item.id` o `page_id` repetido; página con dos originales; editada sin su original;
  - en una entrevista `granted`: tramo de consentimiento o marcador fuera del audio; `duration_ms` que no coincide con las tramas;
  - `fetch.txt`;
  - manifiesto JSON o archivo de BagIt demasiado grande; demasiadas entradas en el zip; archivo que supera el límite.
- [ ] Cómo comparar un paquete generado por la app con un ejemplo: no byte a byte (cambian ids, fechas y metadatos del zip), sino el árbol descomprimido y el manifiesto normalizado.

Riesgo alto: es un contrato entre dos apps. Cambiarlo después obliga a mantener versiones.

### Fase 2: importador en EntropIA Lite/Pro

Repo: `EntropIA-Pro-Lite`. Es código compartido: Lite y Pro lo tienen igual.

**Cambios previos en el escritorio.** Cada uno con sus tests:

1. **Leer zip también en Lite:** la librería `zip` deja de depender de `local-ml`, o se elige otra que soporte Zip64. Es una dependencia nueva para Lite.
2. **Ficha a salvo:** el guardado de la ficha toma las claves reservadas de la base y usa `expectedUpdatedAt` (ver «Ficha de datos»).
3. **Freno de transcripción externa** en `transcription/mod.rs:631` (ver «Consentimiento oral», punto 7).
4. **Freno de nube** en el motor de sync, o el bloqueo provisorio (punto 8).
5. **Espacio libre en todas las plataformas:** medirlo con `fs2::available_space`, como ya hace `src/db/compact.rs`. Hoy el chequeo de espacio del runtime no corre fuera de Windows.

**Entrada:** «Importar paquete de EntropIA App» en la pantalla de importación, y también arrastrando el `.zip`.

**Validar todo antes de escribir nada.** Las rutas se tratan solo como nombres de entrada del zip, nunca como rutas del disco.

- Zip:
  - sin rutas absolutas ni `..`, sin enlaces simbólicos, sin entradas cifradas ni duplicadas, sin nombres que choquen por mayúsculas o Unicode;
  - Zip64 soportado;
  - la cantidad de entradas se mira en el final del zip antes de leer el índice, y tiene un tope.
- Límites contados sobre los bytes que realmente se descomprimen, no sobre lo que declaran las cabeceras: por entrada, en total y en cantidad de entradas. El manifiesto JSON y los archivos de BagIt tienen topes propios antes de leerlos.
- BagIt: `manifest-sha256.txt`, `tagmanifest-sha256.txt` y `Payload-Oxum` correctos, sin `fetch.txt`.
- Manifiesto: `schema_version` conocida, cruce completo con `manifest-sha256.txt` y reglas de estructura de cada ítem.
- Contenido:
  - la extensión tiene que corresponder al rol (imagen o audio; PDF no entra en v1) y el contenido tiene que coincidir con la extensión (firma de los primeros bytes);
  - cada imagen se decodifica entera, dentro del tope de 100 megapíxeles: así se detecta también un JPEG dañado en el medio;
  - el audio tiene que ser AAC-LC en ADTS, y su duración, contada por tramas, tiene que coincidir con `duration_ms`.
- Espacio libre: alcanza para lo que se va a escribir, con margen.

**Resumen previo:**

- cuántos documentos, fotos y entrevistas trae y cuánto pesa;
- la huella del paquete;
- qué ítems son nuevos, cuáles se actualizan, cuáles se saltean y por qué;
- los conflictos de la ficha y los cambios de consentimiento que piden confirmación;
- las entrevistas con consentimiento marcado después (`marked_later`);
- si el archivo se sincroniza con EntropIA-Cloud: qué entrevistas se van a subir y cuáles no se importan por no tener permiso de nube (mientras no exista el freno de nube).

El usuario elige una colección nueva (con el nombre del lote) o una existente.

**Ítems nuevos:**

- **Ids iguales en todas las PCs:** el id del ítem y de cada asset se derivan del paquete (UUID v5 de `batch.id` + `item.id`, y de `page_id`). Si dos PCs importan el mismo paquete y después sincronizan, es el mismo ítem, no dos.
- **Título y páginas:** el título va en `items.title`; las páginas, con `sort_index` en el orden de `pages`.
- **Original y editada:** siguen la convención de versiones de imagen. El original es el archivo base y la editada es su versión `_vN`, con `assets.path` apuntando a la editada (`image_versions.rs:3-9`). Los dos nombres salen del mismo prefijo, y el número de versión lo calcula la misma función que usa `image_edit.rs`; si no, el visor no reconoce la versión. Así el OCR usa la editada y, en la PC que importó, el visor permite volver al original.
  - No usar el original como asset padre: quedaría oculto y también pasaría por OCR.
  - Por sync solo viaja la editada (el archivo de `assets.path`): en otra PC no se puede volver al original. El original queda siempre en el paquete.
- **Procedencia lógica:** `originalPath` = `EntropIA App/<nombre del lote> · <primeros 8 de batch.id>/<archivo>`.
  - El nombre del lote se sanea (sin `/`, `\` ni caracteres de control, hasta 100 caracteres) y se fija en la primera importación de ese `batch.id`. Si después se renombra el lote en el teléfono, el grupo no cambia.
  - `<archivo>` es el original de la primera página (documento) o el archivo del ítem (foto, entrevista).
  - Hoy el import guarda la ruta real del archivo (`ingest.rs:331-345`): hay que permitir este valor.
  - La regla de duplicados por ruta, tamaño y fecha no se aplica a los ítems de paquete; se aplica la identidad de abajo.
- **Ficha:** como dice «Ficha de datos».

**Identidad y revisiones.** Cada `batch.id` + `item.id` corresponde a un solo ítem en todo el archivo.

| Llega | Qué pasa |
|---|---|
| Un ítem que no existe | Se importa. |
| La misma `revision`, con el mismo contenido | Se saltea; el resumen dice dónde está. |
| La misma `revision`, con otro contenido | Error en ese ítem: el paquete fue alterado o hay un bug. |
| Una `revision` menor que la importada | Se saltea, con aviso de versión vieja. |
| Una `revision` mayor | Se combina, como dice la lista de abajo. |

Al combinar una `revision` mayor:

- **Título y ficha:** comparación de tres puntas entre lo importado la última vez, lo que hay hoy en el escritorio y lo que trae el teléfono.
  - Si en el escritorio no cambió, se toma el valor del teléfono.
  - Si solo cambió en el escritorio, queda el del escritorio.
  - Si cambió en los dos, queda el del escritorio y el resumen muestra el conflicto para que el usuario elija.
- **Páginas, por `page_id`:**
  - una página nueva se agrega;
  - si cambia el orden, se actualiza su `sort_index`;
  - una edición nueva entra como otra versión `_vN` de su página. El OCR de esa página queda marcado como desactualizado y se ofrece rehacerlo, sin pisar correcciones manuales: hoy el escritorio no lo vuelve a ofrecer si ya existe (`eligibility.rs:321`);
  - una página que ya no está no se borra: pasa al final, en su orden anterior, marcada como retirada en el teléfono, y el resumen la lista para que el usuario decida;
  - si cambia el original de un `page_id`, es un error en ese ítem, porque los originales no cambian.
- **Audio:** si cambia su sha256, es un error en ese ítem, porque el audio nunca cambia.
- **Consentimiento y marcadores:** se aplican como dice «Consentimiento oral».
- **Chequeo de revisión al escribir:** el resumen se calcula con la fecha de actualización del ítem. La escritura usa esa fecha como esperada (`update_item`, `corpus/commands.rs:595-600`). Si el ítem cambió en el medio, por el usuario o por el sync, se recalcula la combinación y se vuelve a mostrar.

**Orden de escritura.** Nunca quedan filas apuntando a archivos ausentes, y la recuperación solo borra lo que el importador escribió. Por cada ítem:

1. Se anota en una tabla local (fuera del sync) qué archivos se van a escribir, con su sha256.
2. Cada archivo se escribe con un nombre temporal propio de esta importación (`.import-<id>-<nombre>.part`) en la carpeta final del ítem, mientras se recalcula su sha256. Si no coincide con el manifiesto (por ejemplo, porque el zip cambió después de validarlo), se aborta.
3. Se fuerza a disco (`fsync`) el archivo y se renombra a su nombre final sin pisar nada que exista. Después se fuerza a disco la carpeta. Una versión nueva siempre es un archivo nuevo.
4. En una sola transacción, con el chequeo de revisión, se crean o actualizan las filas del ítem y se marca la anotación como terminada.

**Recuperación en cada arranque.** Es un paso propio, no el barrido de huérfanos (que corre una sola vez por archivo). Por cada anotación sin terminar:

- borra sus archivos `.part`;
- borra un archivo final solo si su sha256 coincide con el anotado: así nunca toca una edición ajena que haya aparecido con ese nombre;
- marca la anotación como deshecha.

Reimportar el paquete completa los ítems que no llegaron a confirmarse.

**Mismo camino que el import de hoy:** extender el servicio de `corpus/ingest.rs` en vez de escribir filas a mano. Así se respetan las rutas relativas, el historial de cada archivo y el índice de búsqueda. Pero no usar su limpieza ante fallas (`discard`, `ingest.rs:478-481`) en una combinación: borra la carpeta entera del ítem, con los archivos que ya tenía.

**Acuse de recibo:** al terminar, Lite/Pro muestra un código: los primeros 8 caracteres del sha256 de la lista ordenada de pares `item.id` + `revision` que quedaron importados. También lista lo que no entró. El teléfono calcula el código que espera si entró todo lo exportado.

**Después de importar:**

- Ofrecer el OCR de los documentos y la transcripción de las entrevistas, respetando los permisos del consentimiento.
- Deseable: sugerir los nombres de `participants` para las etiquetas de hablantes y el idioma de la ficha para la transcripción. El usuario confirma cuál es cuál: el rol no identifica a una persona, y la transcripción puede devolver hablantes sin rol.

**Audios largos: condición para salir de esta fase.** Una entrevista de 2 horas tiene que poder escucharse y transcribirse en Lite y en Pro:

- vista previa: hoy el WAV en la caché pesa unos 691 MB (mono, 48 kHz, 16 bits) y la interfaz lo lee entero;
- transcripción local de Pro: hoy junta unos 1,4 GB de muestras en memoria;
- faster-whisper: hoy se corta a los 30 minutos de proceso (`engine.rs:28`);
- AssemblyAI: hoy cada pedido se corta a los 120 segundos, así que subir 115 MB pide unos 8 Mbit/s de subida; y la espera del resultado se corta a los 30 minutos (`assemblyai/config.rs:32-40`).

Lo que no alcance se arregla en `EntropIA-Pro-Lite` antes de la fase 4: vista previa y transcripción por tramos, límites de tiempo según el tamaño del archivo. Si no, la app limita la duración de las entrevistas a lo que el escritorio puede trabajar.

**Vista del ítem:** mostrar la ficha, el tramo de consentimiento, los permisos, `marked_later` y los marcadores.

**Tests:**

- Validación:
  - cada paquete inválido de la fase 1 da su error y no deja nada escrito, ni en la base ni en disco;
  - el paquete mixto importa todo salvo la entrevista `pending`, y la lista en el resumen.
- Cortes:
  - un corte después de escribir un `.part`, después de renombrarlo y durante la transacción: al arrancar no quedan archivos sueltos ni filas sin archivo, y reimportar completa;
  - un archivo con el mismo nombre final pero otro contenido no se borra al recuperar;
  - un zip que cambia entre la validación y la copia aborta la importación.
- Identidad:
  - reimportar el mismo paquete no duplica, aunque se elija otra colección;
  - dos archivos que importan el mismo paquete dan los mismos ids.
- Revisiones:
  - la revisión 2 de ejemplo reordena por `page_id`, agrega la página nueva, deja la retirada al final y marcada, y agrega la edición como versión con el OCR desactualizado;
  - la ficha se combina sin pisar lo corregido en el escritorio, y los conflictos se muestran;
  - un audio u original distinto da error;
  - una revisión vieja se saltea;
  - un cambio en el ítem entre el resumen y la escritura obliga a recalcular.
- Consentimiento:
  - uno más restrictivo se aplica solo; uno más amplio pide confirmación;
  - una entrevista sin permiso de transcripción externa nunca llega a AssemblyAI, en Lite ni en Pro, en ninguno de los cuatro caminos, incluido un fallo del motor local a mitad de camino;
  - una entrevista sin permiso de nube no sube al sync, ni sus filas ni sus archivos; o, con el bloqueo provisorio, no se importa en un archivo sincronizado;
  - con una entrevista abierta en el editor, una importación que restringe el consentimiento no se deshace al editar la ficha.
- Contenido:
  - el documento de varias páginas conserva el orden, y la página editada muestra la editada con el original como versión anterior;
  - editar un campo de la ficha no rompe `__entropia_app_capture` ni los participantes;
  - los ítems del paquete aparecen agrupados por lote, aunque el lote se haya renombrado;
  - la ficha, el consentimiento, los permisos, `marked_later` y los marcadores aparecen en el ítem.
- Acuse de recibo: con todo importado, coincide con el del teléfono; con un ítem fallido, no coincide.
- Audios largos: la entrevista de 2 horas, en todos los caminos de arriba.

Actualizar el manual (`es` y `en`).

Riesgo alto: abre archivos que vienen de afuera, cambia un contrato, suma una tabla a la base y una dependencia a Lite, y toca el sync y la transcripción. Cada cambio previo lleva su propio commit; el importador lleva verificación independiente.

### Fase 3: app Android, primera versión

**Imprescindible:**

- **Lotes:** lista, crear, renombrar y espacio usado.
- **Lote:** sus capturas con estado y fecha; botones Documento, Foto y Entrevista; Exportar.
- **Documento:** captura de varias páginas con la cámara de la app; recortar, enderezar y rotar cada página; reordenar y borrar páginas; ficha. El original siempre se guarda con sus píxeles sin tocar, y la edición es un archivo aparte. Volver a sacar una página crea una página nueva.
- **Foto:** cámara a la resolución definida en la fase 0, en JPEG y sin recorte automático; ficha.
- **Entrevista:**
  - ficha previa (participantes, lugar, idioma);
  - consentimiento oral con sus tres estados y sus dos permisos;
  - grabación con tiempo, nivel de audio y pausa, que sigue con la pantalla apagada y sobrevive a un cierre;
  - ficha final.
- **Exportar:**
  - resumen, tamaño y huella;
  - comprobar el espacio libre antes de empezar;
  - generar el paquete solo con entrevistas `granted`, cumpliendo los límites del contrato;
  - compartirlo o guardarlo en una carpeta;
  - el zip queda en la app hasta que se confirme el acuse de recibo o el usuario lo borre. Volver de la hoja de compartir no lo borra: el receptor puede seguir leyéndolo. Su peso se ve en «espacio usado».
- **Borrar:** nunca automático.
  - La app recuerda qué revisión de cada ítem viajó en qué paquete, y calcula el acuse de recibo que espera.
  - El usuario escribe en el teléfono el código que muestra Lite/Pro. Si coincide, puede borrar todo lo que viajó en ese paquete.
  - Si no coincide (la importación fue parcial), no se borra nada en bloque: cada ítem se borra a mano, con aviso.
  - Lo que no viajó (entrevistas sin `granted`, ítems nuevos o cambiados después de exportar) nunca entra en un borrado en bloque.
- **Ajustes:**
  - fórmula de consentimiento;
  - datos por defecto de la ficha y GPS;
  - idioma de la app (`es` y `en`).

**Después:**

- Grabación en WAV sin compresión. Pide soporte de audios grandes en el escritorio: un WAV mono de 48 kHz llega a 1 GiB en unas 3 horas.
- Fotos asociadas a una entrevista, por ejemplo documentos que muestra la persona entrevistada.
- Paquete con contraseña.
- Partir paquetes grandes en varias partes.
- Firmar los paquetes con una clave del dispositivo, para probar su origen.
- Acuse de recibo por QR, ítem por ítem, para borrar solo lo que llegó en una importación parcial.

**Tests:**

- Rust: el paquete armado cumple el JSON Schema, el cruce con BagIt, las reglas de estructura, los checksums y el cálculo de `duration_ms`; la comparación normalizada con los ejemplos de la fase 1; el acuse de recibo esperado.
- Interfaz: flujos de lote, documento, foto, entrevista, los tres estados del consentimiento, los dos permisos, la exportación y el borrado con y sin acuse coincidente.
- Privacidad: los JPEG del paquete no traen ubicación con el GPS apagado, y la traen con el GPS prendido.
- A mano en el teléfono:
  - grabación larga con pantalla apagada;
  - cierre forzado a mitad de grabación: en `pending`, en `granted` y justo después de tocar «Consentimiento registrado»;
  - marcar un consentimiento después exige escuchar el tramo entero;
  - poco espacio libre al exportar;
  - un paquete exportado e importado en Lite y en Pro, con el acuse de recibo.

### Fase 4: distribución en Android

Condición para empezar: la prueba de audios largos de la fase 2 pasa, o la app limita la duración de las entrevistas.

- **Firma:** la clave de firma se guarda fuera del repo, en los secretos de CI y con copia segura. Si se pierde, no se puede actualizar la app.
- **Canal inicial:** APK en GitHub Releases, para probar con usuarios reales. Google Play después: cuenta de desarrollador, revisión, declaración del uso del micrófono en primer plano y de los datos personales.
- **Verificación de desarrollador:** Google anunció que, desde 2026 y por países, también las apps instaladas fuera de Play tienen que venir de un desarrollador verificado. Revisar el estado antes de publicar.
- **CI:** workflow nuevo que compila la app de Android, la firma y deja el APK o AAB como artefacto.

Riesgo alto: toca la entrega y la CI. Lleva su propio commit y revisión.

### Fase 5: iOS

- Requiere una Mac con Xcode y una cuenta de Apple Developer (USD 99 por año).
- Escaneo de documentos con VisionKit; grabación en segundo plano con el modo de audio de iOS; exportación con la hoja de compartir de iOS.
- El mismo formato de paquete: Lite/Pro no cambia.

## Riesgos

| Riesgo | Mitigación |
|---|---|
| El ahorro de batería de algunos fabricantes corta grabaciones largas. | Servicio en primer plano con notificación; guía por marca para excluir la app; prueba de 2 horas en la fase 0. |
| Un cierre inesperado pierde la grabación o la deja ilegible. | Formato que sobrevive al corte; al recuperar se corta en la última trama completa; pérdida máxima medida en la fase 0. |
| Una entrevista sin consentimiento registrado sale del teléfono. | Estados `pending`, `granted` y `denied`; solo se exporta e importa `granted`; marcar después exige escuchar el tramo y queda a la vista en Lite/Pro. |
| El audio llega a AssemblyAI o a EntropIA-Cloud sin permiso. | Dos permisos aparte, controlados en la función que sube a AssemblyAI y en el sync; mientras no exista el freno de nube, esas entrevistas no entran en un archivo sincronizado. |
| Una edición de la ficha en el escritorio deshace un cambio de consentimiento. | Las claves reservadas se toman de la base al guardar, con chequeo de revisión. |
| Un paquete malicioso o roto al importar. | Validación completa antes de escribir, rutas tratadas solo como nombres del zip, imágenes decodificadas enteras, reglas de estructura y tests con paquetes inválidos. |
| Una importación cortada deja ítems a medias, filas sin archivo o borra algo ajeno. | Archivos primero, forzados a disco, con nombre temporal propio; filas después; recuperación en cada arranque que solo borra lo que coincide con lo anotado. |
| Una revisión del teléfono pisa lo corregido en el escritorio, o pega una edición en la página equivocada. | Comparación de tres puntas con chequeo de revisión al escribir; páginas identificadas por `page_id`. |
| Los checksums no prueban quién hizo el paquete. | Ampliar el consentimiento pide confirmación; firmar paquetes queda para después. |
| Se borra en el teléfono algo que no llegó. | Borrado en bloque solo con el acuse de recibo completo; lo demás, a mano. |
| Dos PCs importan el mismo paquete y el sync los duplica. | Ids derivados del paquete, iguales en todas las PCs. |
| Audios largos que el escritorio no puede trabajar. | Prueba de 2 horas como condición antes de distribuir; si no, la app limita la duración. |
| Paquetes de varios GB. | Zip64 en los dos lados; recomendar cable o Drive, porque la mensajería suele tener límites; partir paquetes queda para después. |
| Las entrevistas son datos personales y el paquete viaja sin cifrar. | Aviso al exportar e importar; paquete con contraseña como mejora; revisar la normativa local (Ley 18.331 en Uruguay, Ley 25.326 en Argentina). |
| La ubicación se filtra en las fotos aunque el GPS esté apagado. | La app no escribe la ubicación, quita la que venga y un test lo comprueba. |
| El backup automático de Android saca datos del teléfono. | Backup desactivado y reglas de extracción que excluyen todo; prueba en la fase 0. |
| La cámara guarda en HEIC, que Lite/Pro no acepta. | Cámara dentro de la app con salida JPEG. |
| El escáner de ML Kit necesita Google Play services, puede pedir red la primera vez y no entrega el original. | Solo se usa si cumple los criterios de la fase 0; el recorte manual por cuatro esquinas está siempre disponible. |
| Imágenes grandes llenan la memoria del WebView o del escritorio. | La interfaz muestra miniaturas; los originales nunca pasan por el puente; tope de 100 megapíxeles. |
| Tauri en móvil está menos probado que en escritorio. | Lo nativo va en un plugin propio y chico; la fase 0 lo prueba antes de invertir. |

## Fuera de alcance por ahora

- OCR y transcripción en el teléfono.
- EntropIA-Cloud desde el teléfono y transferencia por Wi-Fi local con QR. Se pueden sumar después con el mismo formato: los checksums sha256 del paquete encajan con el almacenamiento de Cloud (`/v1/blobs/{sha256}`).
- Que el original viaje por sync a otras PCs.
- Retiro del consentimiento después de importar.
- iOS, hasta la fase 5.
- Edición avanzada de imagen o de audio.

## Próximo paso

Aprobar el plan y arrancar la fase 0 (prueba técnica en tu teléfono). La parte de imágenes y ficha del formato se puede ir escribiendo en paralelo; el contrato se cierra con los resultados de la fase 0.
