/**
 * T8 (S2h): backend error messages shown to the user, translated.
 *
 * The store speaks English, the exporter Spanish, and the capture plugin
 * mostly Spanish; the mapper turns every known message into friendly `es`
 * / `en` text. Unknown messages surface as `Error: <text>` so raw backend
 * text never shows bare. Screens call this instead of showing raw errors.
 */

import type { Lang } from "./i18n";

interface Entry {
  es: string;
  en: string;
}

/** Exact backend messages with their friendly translations. */
const KNOWN: Record<string, Entry> = {
  // Store: batches and items.
  "store is not initialized": {
    es: "El almacén no está listo. Reiniciá la app.",
    en: "The store is not ready. Restart the app.",
  },
  "batch not found": { es: "No se encontró el lote.", en: "Batch not found." },
  "batch is not empty": {
    es: "Solo se puede borrar un lote vacío.",
    en: "Only an empty batch can be deleted.",
  },
  "batch name must be 1-200 chars": {
    es: "El nombre tiene que tener entre 1 y 200 caracteres.",
    en: "The name must be 1–200 characters.",
  },
  "type must be document|photo|interview": {
    es: "Tipo de registro inválido.",
    en: "Invalid record type.",
  },
  "captured_at must be RFC 3339 with a time zone offset": {
    es: "La fecha de captura no es válida.",
    en: "The capture date is invalid.",
  },
  "metadata must be valid JSON": {
    es: "La ficha no es válida.",
    en: "The record is invalid.",
  },
  "metadata must be a JSON object": {
    es: "La ficha no es válida.",
    en: "The record is invalid.",
  },
  "metadata.title is required (1-500 chars)": {
    es: "El título es obligatorio (1–500 caracteres).",
    en: "The title is required (1–500 characters).",
  },
  "participants must be valid JSON": {
    es: "Los participantes no son válidos.",
    en: "The participants are invalid.",
  },
  "participants must be a JSON array": {
    es: "Los participantes no son válidos.",
    en: "The participants are invalid.",
  },
  "participant.name is required": {
    es: "Falta el nombre de un participante.",
    en: "A participant name is missing.",
  },
  "participant.name must be 1-200 chars": {
    es: "Un nombre de participante es demasiado largo.",
    en: "A participant name is too long.",
  },
  "participant.role must be interviewer|interviewee": {
    es: "Un rol de participante no es válido.",
    en: "A participant role is invalid.",
  },
  "participants are interview-only": {
    es: "Solo las entrevistas llevan participantes.",
    en: "Only interviews take participants.",
  },
  "item not found": { es: "No se encontró el registro.", en: "Record not found." },
  "item is not exportable": {
    es: "El registro no se puede exportar.",
    en: "The record cannot be exported.",
  },
  "item is deleted": { es: "El registro ya está borrado.", en: "The record is deleted." },
  "item is already in that batch": {
    es: "El registro ya está en ese lote.",
    en: "The record is already in that batch.",
  },
  "nothing to update": { es: "No hay nada para guardar.", en: "Nothing to save." },
  "only documents take pages": {
    es: "Solo los documentos llevan páginas.",
    en: "Only documents take pages.",
  },
  "a document keeps at least one page": {
    es: "El documento conserva al menos una página.",
    en: "The document keeps at least one page.",
  },
  "page already has its original": {
    es: "La página ya tiene su original.",
    en: "The page already has its original.",
  },
  "page belongs to another item": {
    es: "La página es de otro registro.",
    en: "The page belongs to another record.",
  },
  "page not found": { es: "No se encontró la página.", en: "Page not found." },
  "item has no pages": {
    es: "El documento todavía no tiene páginas.",
    en: "The document has no pages yet.",
  },
  "reorder must list every page exactly once": {
    es: "El reorden tiene que listar cada página una vez.",
    en: "Reordering must list every page exactly once.",
  },
  "audio is interview-only": {
    es: "El audio es solo para entrevistas.",
    en: "Audio is interview-only.",
  },
  "audio takes no page": { es: "El audio no lleva página.", en: "Audio takes no page." },
  "audio needs duration_ms": {
    es: "Falta la duración del audio.",
    en: "The audio duration is missing.",
  },
  "duration_ms is audio-only": {
    es: "La duración es solo para audio.",
    en: "Duration is audio-only.",
  },
  "duration_ms must be 1-86400000": {
    es: "La duración del audio no es válida.",
    en: "The audio duration is invalid.",
  },
  "an interview keeps its single audio file": {
    es: "La entrevista ya tiene su audio registrado.",
    en: "The interview already has its audio.",
  },
  "recording belongs to another interview": {
    es: "Esta grabación la inició otra entrevista: no se registró aquí.",
    en: "That recording was started by another interview: it was not registered here.",
  },
  "edited needs its original on the same page": {
    es: "La edición necesita su original en la misma página.",
    en: "The edit needs its original on the same page.",
  },
  "documents need a page": {
    es: "El documento necesita una página.",
    en: "The document needs a page.",
  },
  "photos take no pages": {
    es: "Las fotos no llevan páginas.",
    en: "Photos take no pages.",
  },
  "interviews take audio, not originals": {
    es: "Las entrevistas llevan audio, no originales.",
    en: "Interviews take audio, not originals.",
  },
  "interviews take audio, not edited images": {
    es: "Las entrevistas llevan audio, no imágenes editadas.",
    en: "Interviews take audio, not edited images.",
  },
  "role must be original|edited|audio": {
    es: "Rol de archivo inválido.",
    en: "Invalid file role.",
  },
  "filter must be original|enhanced|bw": {
    es: "Filtro de edición inválido.",
    en: "Invalid edit filter.",
  },
  // T8 S6a edited-output filter (CapturePlugin/ImageEdit rejections).
  "Filtro no válido": {
    es: "Filtro de edición inválido.",
    en: "Invalid edit filter.",
  },
  "No hay memoria suficiente para aplicar el filtro": {
    es: "No hay memoria suficiente para aplicar el filtro. Probá con una imagen más chica.",
    en: "Not enough memory to apply the filter. Try a smaller image.",
  },
  "file not found inside the app files dir": {
    es: "No se encontró el archivo en la app.",
    en: "The file was not found in the app.",
  },
  "file is outside the app files dir": {
    es: "El archivo está fuera de la app.",
    en: "The file is outside the app.",
  },
  "path must be relative to the app files dir": {
    es: "La ruta tiene que estar dentro de la app.",
    en: "The path must stay inside the app.",
  },
  "path must not be empty": {
    es: "La ruta no puede estar vacía.",
    en: "The path cannot be empty.",
  },
  "path must not escape the app files dir": {
    es: "La ruta no puede salir de la app.",
    en: "The path cannot leave the app.",
  },
  "setting key must not be empty": {
    es: "La clave de ajuste no puede estar vacía.",
    en: "The setting key cannot be empty.",
  },
  // Store: consent and markers.
  "consent is interview-only": {
    es: "El consentimiento es solo para entrevistas.",
    en: "Consent is interview-only.",
  },
  "status must be pending|granted|denied": {
    es: "Estado de consentimiento inválido.",
    en: "Invalid consent status.",
  },
  "start_ms must be >= 0": {
    es: "El inicio del tramo no es válido.",
    en: "The segment start is invalid.",
  },
  "end_ms must be >= 1": {
    es: "El fin del tramo no es válido.",
    en: "The segment end is invalid.",
  },
  "formula_version must be >= 1": {
    es: "La versión de la fórmula no es válida.",
    en: "The formula version is invalid.",
  },
  "granted needs end_ms": {
    es: "Falta el fin del tramo de consentimiento.",
    en: "The consent segment end is missing.",
  },
  "granted needs formula text (1-2000 chars)": {
    es: "Falta la fórmula de consentimiento.",
    en: "The consent formula is missing.",
  },
  "consent needs 0 <= start_ms < end_ms": {
    es: "El tramo de consentimiento no es válido.",
    en: "The consent segment is invalid.",
  },
  "consent end_ms is past the recovered audio": {
    es: "El tramo marcado quedó fuera del audio recuperado.",
    en: "The marked segment is past the recovered audio.",
  },
  "marked_later needs the whole segment listened": {
    es: "Escuchá el tramo entero antes de marcarlo después.",
    en: "Listen to the whole segment before marking it later.",
  },
  "marked_later needs marked_by": {
    es: "Falta quién marcó el consentimiento.",
    en: "Missing who marked the consent.",
  },
  "marked_by only applies to marked_later": {
    es: "Quién lo marcó solo vale al marcar después.",
    en: "Who marked it only applies when marking later.",
  },
  "marked_later only applies when granting": {
    es: "Marcar después solo vale al otorgar.",
    en: "Marking later only applies when granting.",
  },
  "marked_* only applies when granting": {
    es: "Esos datos solo valen al otorgar.",
    en: "That data only applies when granting.",
  },
  "denied is terminal: delete the recording": {
    es: "El consentimiento denegado es final: borrá la grabación.",
    en: "Denied consent is final: delete the recording.",
  },
  "granted returns to pending only past the recovered duration": {
    es: "Solo vuelve a pendiente si el audio recuperado perdió el tramo.",
    en: "It only goes back to pending when the recovered audio lost the segment.",
  },
  "recovered duration is past the audio": {
    es: "La duración recuperada supera el audio.",
    en: "The recovered duration is past the audio.",
  },
  "consent transition not allowed": {
    es: "Ese cambio de consentimiento no está permitido.",
    en: "That consent change is not allowed.",
  },
  "ms must be >= 0": { es: "El marcador no es válido.", en: "The marker is invalid." },
  "marker text must be 1-500 chars": {
    es: "El texto del marcador tiene que tener entre 1 y 500 caracteres.",
    en: "Marker text must be 1–500 characters.",
  },
  "markers are interview-only": {
    es: "Los marcadores son solo para entrevistas.",
    en: "Markers are interview-only.",
  },
  "marker ms is past the audio": {
    es: "El marcador quedó fuera del audio.",
    en: "The marker is past the audio.",
  },
  // Store: exports and receipt.
  "an export carries at least one item": {
    es: "El paquete tiene que llevar al menos un ítem.",
    en: "The package must carry at least one item.",
  },
  "fingerprint must be 8 hex chars": {
    es: "La huella tiene que tener 8 caracteres hexadecimales.",
    en: "The fingerprint must be 8 hex characters.",
  },
  "export zip is missing from the app files dir": {
    es: "No se encontró el zip del paquete en la app.",
    en: "The package zip was not found in the app.",
  },
  "export not found": {
    es: "No se encontró el paquete.",
    en: "Package not found.",
  },
  "export is not confirmed": {
    es: "El paquete todavía no tiene el acuse confirmado.",
    en: "The package receipt is not confirmed yet.",
  },
  "receipt code does not match": {
    es: "El código no coincide: la importación fue parcial, no se borró nada en bloque.",
    en: "The code does not match: the import was partial, nothing was bulk-deleted.",
  },
  "formula is too long (max 2000 chars)": {
    es: "La fórmula no puede pasar los 2000 caracteres.",
    en: "The formula cannot exceed 2000 characters.",
  },
  // Exporter (Spanish backend).
  "lote no encontrado": { es: "No se encontró el lote.", en: "Batch not found." },
  "No hay contenido para exportar: el lote no tiene ítems con contenido exportable": {
    es: "No hay contenido para exportar: el lote no tiene ítems con contenido exportable.",
    en: "Nothing to export: the batch has no exportable content.",
  },
  "el lote supera el límite de 100 GiB descomprimidos": {
    es: "El lote supera el límite de 100 GiB.",
    en: "The batch exceeds the 100 GiB limit.",
  },
  "el lote supera el límite de 100 000 archivos": {
    es: "El lote supera el límite de 100 000 archivos.",
    en: "The batch exceeds the 100,000-file limit.",
  },
  "no se pudo crear la carpeta de exportación": {
    es: "No se pudo crear la carpeta de exportación.",
    en: "Could not create the export folder.",
  },
  "no se pudo crear el paquete": {
    es: "No se pudo crear el paquete.",
    en: "Could not create the package.",
  },
  "no se pudo cerrar el paquete": {
    es: "No se pudo cerrar el paquete.",
    en: "Could not close the package.",
  },
  "no se pudo escribir el paquete": {
    es: "No se pudo escribir el paquete.",
    en: "Could not write the package.",
  },
  "no se pudo leer el archivo": {
    es: "No se pudo leer el archivo.",
    en: "Could not read the file.",
  },
  "no se pudo medir el paquete": {
    es: "No se pudo medir el paquete.",
    en: "Could not measure the package.",
  },
  "no se pudo armar el manifiesto": {
    es: "No se pudo armar el manifiesto.",
    en: "Could not build the manifest.",
  },
  "no se pudo abrir la caché": {
    es: "No se pudo abrir la caché.",
    en: "Could not open the cache.",
  },
  "no se pudo crear el paquete: nombre inválido": {
    es: "No se pudo crear el paquete: nombre inválido.",
    en: "Could not create the package: invalid name.",
  },
  // Capture plugin (Spanish backend) and native rejections.
  "unsupported on this platform": {
    es: "No soportado en esta plataforma.",
    en: "Unsupported on this platform.",
  },
  // T12 B page-flatten rejections (R3-02): the native side tells the
  // two gates apart (Advanced mode off vs the model missing) so the
  // editor can name the recovery (switch mode vs install the model).
  "El modelo de aplanado no está instalado": {
    es: "El modelo de aplanado no está instalado. Instalalo desde Modelos para activar el aplanado.",
    en: "The page-flatten model is not installed. Install it from Models to enable flattening.",
  },
  "El aplanado necesita el modo Avanzada": {
    es: "El aplanado necesita el modo Avanzada. Cambialo en Ajustes > Procesamiento.",
    en: "Flattening needs Advanced mode. Change it in Settings > Processing.",
  },
  "No se pudo aplanar la página": {
    es: "No se pudo aplanar la página. Probá de nuevo.",
    en: "Could not flatten the page. Try again.",
  },
  // T42 S7 OCR rejections (`recognize_text` in CapturePlugin): the
  // native side tells the missing model apart from a failed
  // recognition so the panel can name the recovery (install vs retry).
  "El modelo de reconocimiento de texto no está instalado": {
    es: "El modelo de reconocimiento de texto no está instalado. Instalalo desde Modelos para activar el reconocimiento de texto.",
    en: "The text-recognition model is not installed. Install it from Models to enable text recognition.",
  },
  "No se pudo reconocer el texto": {
    es: "No se pudo reconocer el texto. Probá de nuevo.",
    en: "Could not recognize the text. Try again.",
  },
  // T6 S7 phase-1c model management (Spanish backend).
  "No se encontró el modelo": {
    es: "No se encontró el modelo.",
    en: "Model not found.",
  },
  "No se pudo descargar el modelo": {
    es: "No se pudo descargar el modelo. Revisá la conexión e intentá de nuevo.",
    en: "Could not download the model. Check the connection and try again.",
  },
  "Ya hay una descarga en curso para este modelo": {
    es: "Ya hay una descarga en curso para este modelo.",
    en: "A download is already running for this model.",
  },
  "Instalación cancelada": { es: "Instalación cancelada.", en: "Install cancelled." },
  "No se pudo instalar el modelo": {
    es: "No se pudo instalar el modelo.",
    en: "Could not install the model.",
  },
  "No se pudo borrar el modelo": {
    es: "No se pudo borrar el modelo.",
    en: "Could not delete the model.",
  },
  "No se pudo listar los modelos": {
    es: "No se pudo listar los modelos.",
    en: "Could not list the models.",
  },
  "No se pudo medir el espacio usado": {
    es: "No se pudo medir el espacio usado.",
    en: "Could not measure the space used.",
  },
  "No hay selector de archivos disponible": {
    es: "No hay selector de archivos disponible.",
    en: "No file picker available.",
  },
  "No se pudo leer el archivo elegido": {
    es: "No se pudo leer el archivo elegido.",
    en: "Could not read the chosen file.",
  },
  "Este modelo necesita varios archivos": {
    es: "Este modelo todavía no se puede instalar desde archivo.",
    en: "This model cannot be installed from a file yet.",
  },
  // R1: the new weights verified (size+sha) but do not load — the
  // previous revision stays active and the Models screen shows this.
  "El nuevo modelo no se pudo cargar; se mantiene la versión anterior": {
    es: "El nuevo modelo no se pudo cargar; se mantiene la versión anterior.",
    en: "The new model could not be loaded; the previous version was kept.",
  },
  "Captura cancelada": { es: "Captura cancelada.", en: "Capture cancelled." },
  // T15 P2 camera/photo native rejections (CapturePlugin `thumbnailPhoto`,
  // `editPhoto`, `capturePhoto*`, `autoCorrect*` + `CameraXCaptureActivity`
  // `fail` literals): each one used to surface as `Error: …`.
  "No se pudo tomar la foto": {
    es: "No se pudo tomar la foto.",
    en: "Could not take the photo.",
  },
  "Cámara no lista": {
    es: "Cámara no lista.",
    en: "Camera not ready.",
  },
  "No se pudo iniciar la cámara": {
    es: "No se pudo iniciar la cámara.",
    en: "Could not start the camera.",
  },
  "No se pudo crear la carpeta de salida": {
    es: "No se pudo crear la carpeta de salida.",
    en: "Could not create the output folder.",
  },
  "Falta la carpeta de salida": {
    es: "Falta la carpeta de salida.",
    en: "Output folder is missing.",
  },
  "Falta la ruta de salida": {
    es: "Falta la ruta de salida.",
    en: "Output path is missing.",
  },
  "Permiso de cámara denegado": {
    es: "Permiso de cámara denegado.",
    en: "Camera permission denied.",
  },
  "No se capturó ninguna foto": {
    es: "No se capturó ninguna foto.",
    en: "No photo was captured.",
  },
  "No se capturó ninguna página": {
    es: "No se capturó ninguna página.",
    en: "No page was captured.",
  },
  "Falta la ruta de la foto": {
    es: "Falta la ruta de la foto.",
    en: "Photo path is missing.",
  },
  "No se encontró la foto": {
    es: "No se encontró la foto.",
    en: "Photo not found.",
  },
  "No se pudo leer la foto": {
    es: "No se pudo leer la foto.",
    en: "Could not read the photo.",
  },
  "No se pudo generar la miniatura": {
    es: "No se pudo generar la miniatura.",
    en: "Could not generate the thumbnail.",
  },
  "No se pudo editar la foto": {
    es: "No se pudo editar la foto.",
    en: "Could not edit the photo.",
  },
  "No se pudo guardar la edición": {
    es: "No se pudo guardar la edición.",
    en: "Could not save the edit.",
  },
  "El recorte no es válido": {
    es: "El recorte no es válido.",
    en: "The crop is not valid.",
  },
  "Parámetros no válidos": {
    es: "Parámetros no válidos.",
    en: "Invalid parameters.",
  },
  "No se pudo evaluar la curvatura": {
    es: "No se pudo evaluar la curvatura.",
    en: "Could not evaluate the curvature.",
  },
  "No se pudo sugerir las esquinas": {
    es: "No se pudo sugerir las esquinas.",
    en: "Could not suggest the corners.",
  },
  "No se pudo corregir automáticamente": {
    es: "No se pudo corregir automáticamente.",
    en: "Could not correct automatically.",
  },
  "No se pudo cancelar la corrección": {
    es: "No se pudo cancelar la corrección.",
    en: "Could not cancel the correction.",
  },
  // T15 P2 export share/save native rejections (SAF + FileProvider).
  "No se encontró el paquete para compartir": {
    es: "No se encontró el paquete para compartir.",
    en: "Package not found for sharing.",
  },
  "No se pudo compartir el paquete": {
    es: "No se pudo compartir el paquete.",
    en: "Could not share the package.",
  },
  "No se encontró el paquete para guardar": {
    es: "No se encontró el paquete para guardar.",
    en: "Package not found for saving.",
  },
  "No se pudo guardar el paquete": {
    es: "No se pudo guardar el paquete.",
    en: "Could not save the package.",
  },
  "Guardado cancelado": {
    es: "Guardado cancelado.",
    en: "Save cancelled.",
  },
  "Se está cerrando la grabación; probá de nuevo en unos segundos": {
    es: "Se está cerrando la grabación; probá de nuevo en unos segundos.",
    en: "The recording is still closing; try again in a few seconds.",
  },
  "No se pudo abrir el destino elegido": {
    es: "No se pudo abrir el destino elegido.",
    en: "Could not open the chosen destination.",
  },
  // T33 S7 privacy-policy link (`openUrl` rejections in `OpenUrl.kt`):
  // the URL stays visible as selectable text, so the recovery is to
  // copy the address into the browser by hand.
  "Enlace no válido": {
    es: "El enlace no es válido.",
    en: "The link is not valid.",
  },
  "No se pudo abrir el enlace": {
    es: "No se pudo abrir el enlace. Copiá la dirección en el navegador.",
    en: "Could not open the link. Copy the address into your browser.",
  },
  // T15 P2 recording/location/plugin rejections.
  "No se pudo leer el nivel de audio": {
    es: "No se pudo leer el nivel de audio.",
    en: "Could not read the audio level.",
  },
  "Permiso de Bluetooth denegado": {
    es: "Permiso de Bluetooth denegado.",
    en: "Bluetooth permission denied.",
  },
  "No se pudo listar los micrófonos": {
    es: "No se pudo listar los micrófonos.",
    en: "Could not list the microphones.",
  },
  "No se pudo listar las grabaciones": {
    es: "No se pudo listar las grabaciones.",
    en: "Could not list the recordings.",
  },
  "Falta la ruta de la grabación": {
    es: "Falta la ruta de la grabación.",
    en: "Recording path is missing.",
  },
  "No se pudo leer la ubicación": {
    es: "No se pudo leer la ubicación.",
    en: "Could not read the location.",
  },
  "No se pudo pedir el permiso de ubicación": {
    es: "No se pudo pedir el permiso de ubicación.",
    en: "Could not request the location permission.",
  },
  // F1 `open_app_settings` rejection (CapturePlugin.openAppSettings):
  // the denied banner keeps its retry, so the recovery points back
  // at the manual path through the system settings.
  "No se pudieron abrir los ajustes": {
    es: "No se pudieron abrir los ajustes. Abrilos a mano desde los ajustes del sistema.",
    en: "Could not open the settings. Open them manually from the system settings.",
  },
  // T15 P2 photo-burst total failure: thrown from `createPhotoBurstItems`
  // in the app language, mapped here so neither language shows raw `Error:`.
  "No se pudo guardar la ráfaga": {
    es: "No se pudo guardar la ráfaga",
    en: "Could not save the burst",
  },
  "Could not save the burst": {
    es: "No se pudo guardar la ráfaga",
    en: "Could not save the burst",
  },
  "Permiso de micrófono denegado": {
    es: "Permiso de micrófono denegado.",
    en: "Microphone permission denied.",
  },
  "No se pudo iniciar la grabación": {
    es: "No se pudo iniciar la grabación.",
    en: "Could not start recording.",
  },
  "No se pudo iniciar la grabación; intentá de nuevo": {
    es: "No se pudo iniciar la grabación; intentá de nuevo.",
    en: "Could not start recording; try again.",
  },
  "No se pudo pausar la grabación": {
    es: "No se pudo pausar la grabación.",
    en: "Could not pause recording.",
  },
  "No se pudo reanudar la grabación": {
    es: "No se pudo reanudar la grabación.",
    en: "Could not resume recording.",
  },
  "No se pudo mostrar la notificación de grabación": {
    es: "No se pudo mostrar la notificación de grabación.",
    en: "Could not show the recording notification.",
  },
  "No hay espacio suficiente para grabar": {
    es: "No hay espacio suficiente para grabar. Liberá espacio e intentá de nuevo.",
    en: "Not enough free space to record. Free up space and try again.",
  },
  "No hay espacio suficiente para continuar la grabación": {
    es: "No hay espacio suficiente para continuar la grabación. Liberá espacio e intentá de nuevo.",
    en: "Not enough free space to resume recording. Free up space and try again.",
  },
  "No hay grabación activa": {
    es: "No hay grabación activa.",
    en: "There is no active recording.",
  },
  "No hay grabación en pausa": {
    es: "No hay grabación en pausa.",
    en: "There is no paused recording.",
  },
  "Ya hay una grabación activa": {
    es: "Ya hay una grabación activa.",
    en: "There is already an active recording.",
  },
  "La llamada sigue en curso; esperá a que termine para reanudar": {
    es: "La llamada sigue en curso; esperá a que termine para reanudar.",
    en: "The call is still in progress; wait until it ends to resume.",
  },
  "Se está conectando el micrófono; esperá unos segundos y probá de nuevo": {
    es: "Se está conectando el micrófono; esperá unos segundos y probá de nuevo.",
    en: "The microphone is connecting; wait a few seconds and try again.",
  },
  "No se encontró la grabación": {
    es: "No se encontró la grabación.",
    en: "Recording not found.",
  },
  "No se puede continuar esa grabación": {
    es: "No se puede continuar esa grabación.",
    en: "That recording cannot be resumed.",
  },
  "No se pudo continuar la grabación": {
    es: "No se pudo continuar la grabación.",
    en: "Could not resume the recording.",
  },
  "No se pudo guardar la grabación: no quedó audio válido": {
    es: "No se pudo guardar la grabación: no quedó audio válido.",
    en: "Could not save the recording: no valid audio left.",
  },
  "El tramo nuevo no tiene audio válido; se conservó lo recuperado": {
    es: "El tramo nuevo no tiene audio válido; se conservó lo recuperado.",
    en: "The new part has no valid audio; the recovered part was kept.",
  },
};

function rawMessage(error: unknown): string {
  if (typeof error === "string") return error;
  if (error !== null && typeof error === "object" && "message" in error) {
    return String((error as { message: unknown }).message);
  }
  return String(error);
}

/** True for messages that already carry their details (kept verbatim). */
function isVerbatim(message: string): boolean {
  return (
    message.startsWith("No se pudo cerrar la grabación") ||
    message.startsWith("El servicio está tardando en iniciar")
  );
}

/**
 * Friendly `es`/`en` text for a backend failure. Known messages map to the
 * table; verbatim details pass through; anything else shows as
 * `Error: <text>`.
 */
export function friendlyBackendError(error: unknown, lang: Lang): string {
  const message = rawMessage(error);
  const hit = KNOWN[message];
  if (hit) return lang === "en" ? hit.en : hit.es;
  if (isVerbatim(message)) return message;
  // Item-scoped variants carry the id after a colon: map the prefix.
  const colon = message.indexOf(": ");
  if (colon > 0) {
    const head = KNOWN[message.slice(0, colon)];
    if (head) return lang === "en" ? head.en : head.es;
  }
  return `Error: ${message}`;
}
