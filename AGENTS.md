# EntropIA App — reglas para agentes

## Definición de terminado

Ninguna implementación o corrección se considera finalizada sin ejecutar las pruebas pertinentes sobre la **aplicación compilada en el emulador Android** (`scripts/e2e/android-e2e.sh`), además de las pruebas unitarias (vitest, svelte-check, cargo test, Kotlin).

- Cualquier cambio: como mínimo `scripts/e2e/android-e2e.sh --build --include-tags smoke`.
- Cambios en un área: los flujos con el tag de esa área (`batches`, `capture`, `interview`, `export`, `settings`, `permissions`, `navigation`, `errors`).
- Antes de cada versión para Google Play: la suite completa.

Informar el resultado (flujos que pasaron y fallaron, carpeta de salida). Si no se pudo correr, decirlo y no dar el trabajo por terminado.

Guía completa: [docs/testing/e2e-android.md](docs/testing/e2e-android.md).

## Seguridad

- Las pruebas corren solo en emuladores (`emulator-*`). Nunca instalar, desinstalar, borrar datos ni correr pruebas en un teléfono físico.
- agent-device y Maestro no pueden usar el mismo emulador a la vez.
