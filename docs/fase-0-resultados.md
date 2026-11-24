# Fase 0: resultados de la prueba técnica

La fase 0 se probó en un Samsung Galaxy S22 (SM-S901E), con Android 16 y One UI 8.0, y todo funcionó. Esta nota junta las medidas y las decisiones que pasan a la fase 1, el formato del paquete. El detalle de cada prueba, con sus commits, está en `odd/tasks/fase-0-prueba-tecnica.md`.

## Decisiones para la fase 1

| Tema | Decisión | Por qué |
|---|---|---|
| Audio | **AAC-LC en ADTS** (`.aac`), 48 kHz, mono, 128 kbps | Aguanta 2 h con la pantalla apagada, sobrevive a un cierre inesperado y Lite y Pro lo abren. |
| Duración | `duration_ms` = tramas × 1024 × 1000 / 48000, redondeado | Coincide entre la app, `adts-info` y Lite/Pro, con una diferencia de 1 ms como máximo. |
| Interrupciones | Al recuperar, cortar en la última trama completa; continuar en el mismo archivo y dejar la marca `corte` | Probado: el archivo unido se reproduce entero en Lite y en Pro. |
| Cámara principal | **CameraX dentro de la app**, JPEG, sin ubicación | Entrega el original completo, funciona sin red y no guarda en HEIC. |
| Escáner de ML Kit | Solo como ayuda para documentos, nunca como original | Recorta y endereza, pero no devuelve la foto original. |
| Resolución | La máxima del sensor (12,5 MP en el S22), dentro del tope de 100 MP | Calidad de archivo sin acercarse al límite del escritorio. |
| Peso de las fotos | Bajar la calidad JPEG de CameraX a un valor cercano a 90 en la fase 3 | Hoy pesa 8,7 MB por foto; la cámara del sistema logra 2,8 MB con la misma resolución. |
| Paquete | Zip en modo *store* con **Zip64** y `manifest-sha256.txt` | Probado con 4,8 GB: el sha256 de cada archivo coincide y la memoria quedó plana. |
| Espacio para exportar | Pedir libres unas 2 veces el tamaño del lote, más un margen | El zip temporal más la copia en la carpeta de destino. |
| Backup | `allowBackup="false"` y reglas que excluyen todos los dominios | Android respondió «Backup is not allowed». |

## Medidas

### Grabación larga (T4)

| Medida | Resultado |
|---|---|
| Prueba | 2 h desenchufado, con la pantalla apagada y la batería en el modo por defecto |
| Duración del archivo | 2:00:09 (337.920 tramas): coincide con el reloj, sin cortes |
| Tamaño | 117,7 MB (unos 59 MB por hora, ~131 kbps con las cabeceras ADTS) |
| Batería | del 100 % al 91 %: **9 % en 2 horas** |

### Corte y recuperación (T5)

| Medida | Resultado |
|---|---|
| Archivo recuperado tras un cierre forzado | 0 bytes descartados, sin tramas cortadas |
| Pérdida máxima teórica | una trama, unos 21 ms |
| Archivo unido | 49,941 s según la app y según `adts-info`; 49 s en Lite y en Pro |
| Deslizar la app desde recientes | a veces cierra el proceso y a veces no, según Samsung; la recuperación funciona en los dos casos |

### Cámaras (T6), en modo avión desde el primer uso

| Método | Formato | Resolución | Peso | Ubicación | Original |
|---|---|---|---|---|---|
| CameraX | JPEG | 4080×3060 (12,5 MP) | 8,71 MB | no | sí |
| Cámara del sistema | JPEG | 4000×3000 (12,0 MP) | 2,80 MB | no | sí |
| Escáner de ML Kit | JPEG | 2165×3084 (6,7 MP) | 1,35 MB | sin EXIF | no (lo entrega procesado) |

### Zip grande (T7 y T8)

| Medida | Resultado |
|---|---|
| Zip | 4.831.840.271 bytes, Zip64, 9 entradas más el manifiesto |
| Armado | 40 s, con un máximo de 29 MB de memoria |
| Verificación en la PC | 9 de 9 sha256 coinciden |
| Guardado en una carpeta elegida | 4,5 GB en 31 s |
| Copia a la PC por USB | 39,5 MB/s |

## Defectos encontrados y corregidos

- **La interfaz decía «Detenida» mientras el micrófono grababa.** El inicio se daba por fallido a los 3 s en el hilo principal. Corregido con un inicio sin bloqueo y con la pantalla siguiendo el estado real del servicio.
- **Seis defectos de estado de la interfaz y del grabador**, encontrados por la verificación independiente, con tests de Vitest.
- **El selector de archivos no se abría en Android 11+** por la visibilidad de paquetes.
- **Dos hallazgos de la revisión nativa:** el arranque que nunca termina y el cierre fallido informado como éxito.

## Pendientes para las fases siguientes

- Tests automáticos del lado Kotlin: pausa, errores asíncronos del grabador y la acción «Detener» de la notificación. Hoy se prueban en el teléfono.
- Hallazgos informativos de la revisión, todavía abiertos:
  - el sondeo sigue corriendo en el estado de error;
  - la lista de grabaciones no se refresca tras detener desde la notificación;
  - el escritorio muestra un aviso al abrir.
- Calidad JPEG de CameraX (fase 3).
- Exportar sin pantalla abierta: hoy el armado del zip corre solo con la app en primer plano.
- Los cambios de Lite y Pro que pide el importador: Engram `obs-1d361ca9b09af6cb`.

## Próximo paso

Cerrar el contrato del paquete (fase 1) con estas decisiones: `spec/package-v1.md`, el JSON Schema y los paquetes de ejemplo.
