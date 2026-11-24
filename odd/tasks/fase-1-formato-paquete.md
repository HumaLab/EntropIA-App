# Fase 1: formato del paquete v1

Cerrar el contrato entre EntropIA App y Lite/Pro: especificación, JSON Schema, validador de referencia y paquetes de ejemplo, válidos e inválidos.
Fuentes: `PLAN.md` («Formato del paquete (contrato v1)», «Ficha de datos», «Consentimiento oral», «Fase 1») y `docs/fase-0-resultados.md` (decisiones). Rama: `feat/fase-1-formato-paquete`, local.

## Specs

- S1 (textual): «sigamos en local por ahora»
- S2: Fase 1 de `PLAN.md` (líneas 272-298), textual:
  - S2a: «`package-v1.md`: estructura, campos, reglas y ejemplos.»
  - S2b: «`package-v1.schema.json`.»
  - S2c: «Paquetes de ejemplo válidos:» un documento de varias páginas, con una página editada y otra sin editar; una foto; una entrevista con consentimiento `granted` y marcadores; un paquete mixto con una entrevista `pending` sin `end_ms` («se importa todo salvo esa entrevista»); una revisión 2 del documento («páginas reordenadas, una página nueva, una que ya no está y una edición nueva»).
  - S2d: «Paquetes de ejemplo inválidos, cada uno con el error que tiene que dar:» (lista completa en `PLAN.md` líneas 285-295).
  - S2e: «Cómo comparar un paquete generado por la app con un ejemplo: no byte a byte (cambian ids, fechas y metadatos del zip), sino el árbol descomprimido y el manifiesto normalizado.»
  - S2f: «Riesgo alto: es un contrato entre dos apps. Cambiarlo después obliga a mantener versiones.»
- S3: las decisiones de `docs/fase-0-resultados.md`, «Decisiones para la fase 1»: audio AAC-LC en ADTS, 48 kHz, mono, 128 kbps; `duration_ms` = tramas × 1024 × 1000 / 48000, redondeado, con tolerancia de una trama; marca `corte` al continuar; JPEG de CameraX hasta 100 MP; Zip64; `manifest-sha256.txt`.

## Tasks

| ID | Qué | Specs | Ruta | Estado | Commit |
|---|---|---|---|---|---|
| T1 | `spec/package-v1.md` y `spec/package-v1.schema.json` | S2a, S2b, S2f, S3 | worker | hecha | 4750065 + ajustes de L2 |
| T2 | Validador de referencia `spec/tools/validate-package.py`, que da un código de error estable por regla | S2d, S2f | worker | hecha | d124272, ver L3 |
| T3 | Generador determinista de los ejemplos válidos e inválidos, más los ejemplos | S2c, S2d | worker | hecha: 45 ejemplos | d124272, ver L3 |
| T4 | Comparador normalizado `spec/tools/compare-package.py` | S2e | worker | hecha | d124272 |

## Log

- L1 (textual, pedido de la fase): «sigamos en local por ahora», después de cerrar la fase 0 (`docs/fase-0-resultados.md`).
- L2 (textual): «Los propuestos (recomendado)» (1 GiB por archivo, 100 GiB por paquete, 100.000 entradas, audio de hasta 24 h, manifiesto de hasta 10 MiB); «Se rechaza todo el paquete (recomendado)» (`checksum_mismatch` pasó a alcance paquete); participantes: «lo que te parezca más conveniente» → decisión: `participants` es opcional y puede quedar vacía, para grabar rápido o en entrevistas anónimas, y la ficha se completa después en Lite/Pro.
- L3: T2-T4 hechas.
  - Validador de referencia, generador determinista y comparador en `spec/tools/`. 45 ejemplos en `spec/examples/` (116 KB), con `expected.json`; 5 tests de unittest pasan, incluido que el generador repita los mismos bytes.
  - Huecos del contrato cerrados en 1e65f9c: `package_too_large`, `invalid_bagit_declaration`, `unexpected_entry`, tolerancia de duración |declarado − contado| ≤ 22 ms y precedencia de códigos.
  - Límite conocido: `jpeg_corrupt` solo detecta daño en la estructura de marcadores; un daño solo en los coeficientes necesita un decodificador real, que tendrá el importador de Lite/Pro.
  - `revision_content_conflict`, `original_changed` y `audio_changed` necesitan el historial de importación: los emite el importador, no un paquete suelto.
