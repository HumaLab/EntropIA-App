# Publicación del prototipo en Google Play (prueba interna)

Guía para subir EntropIA App a una pista de **prueba interna**. La revisión de Google para producción puede tardar días; la prueba interna permite instalarla hoy en los teléfonos del equipo.

## 1. Lo que hace el desarrollador (vos)

1. **Clave de carga.** Si todavía no tenés una, creala una sola vez y guardala fuera del repositorio, con copia de seguridad:

   ```sh
   keytool -genkeypair -v -keystore ~/entropia-upload.jks -alias upload \
     -keyalg RSA -keysize 2048 -validity 10000
   ```

2. **Configurar la firma** creando `apps/mobile/src-tauri/gen/android/keystore.properties` (ignorado por git):

   ```properties
   storeFile=/home/<usuario>/entropia-upload.jks
   storePassword=...
   keyAlias=upload
   keyPassword=...
   ```

3. **Compilar el AAB firmado** con Java 21 (el *lint* de release de Android falla con Java 17):

   ```sh
   export JAVA_HOME=~/.jdks/jdk-21*   # Temurin 21
   cd apps/mobile
   pnpm tauri android build --aab --target aarch64 --target armv7
   ```

   Comprobado el 2026-11-26: el AAB pesa unos 38 MB, trae solo `arm64-v8a` y `armeabi-v7a`, y R8 conserva las clases de ONNX Runtime.

   Resultado: `src-tauri/gen/android/app/build/outputs/bundle/universalRelease/app-universal-release.aab`.

4. **Play Console:**
   - Crear la app «EntropIA» (gratuita, aplicación).
   - Activar **Play App Signing** (Google guarda la clave de la app; vos solo la de carga).
   - Pruebas → **Prueba interna** → crear versión → subir el AAB → agregar los correos de los testers.

**Antes de instalar la versión de Play en un teléfono que ya tiene la versión de desarrollo:** las dos están firmadas con claves distintas, así que Android obliga a desinstalar la de desarrollo, y eso **borra sus lotes**. Exportá primero todos los lotes que quieras conservar.

## 2. Formularios de Play Console

| Formulario | Respuesta |
|---|---|
| Política de privacidad | Publicar `politica-de-privacidad.md` en una URL pública (por ejemplo GitHub Pages) |
| Acceso a la app | Toda la funcionalidad está disponible sin credenciales |
| Anuncios | No contiene anuncios |
| Clasificación de contenido | Herramienta / productividad; sin contenido sensible |
| Público objetivo | Mayores de 18 (uso académico) |
| Seguridad de los datos | Ver la tabla siguiente |
| Servicios en primer plano | Tipo `microphone`: grabación de entrevistas iniciada por el usuario, con notificación visible y botón para detenerla. Adjuntar un video corto que lo muestre |
| Ubicación | Solo en primer plano, opcional, apagada por defecto; no se necesita la declaración de ubicación en segundo plano |

### Seguridad de los datos

- **¿Se recopilan o comparten datos?** No. Todo queda en el teléfono; ningún dato llega a los desarrolladores ni a terceros.
- Las exportaciones las inicia el usuario con la hoja de compartir de Android: según las reglas de Play, eso no cuenta como «compartir».
- La descarga opcional de modelos no envía datos del usuario.
- **Cifrado en tránsito:** las descargas usan HTTPS.
- **Borrado:** el usuario borra sus datos desde la app o desinstalándola.

## 3. Ficha de la tienda (borrador)

- **Nombre:** EntropIA
- **Descripción breve (80 caracteres):** Registrá documentos históricos y entrevistas en el teléfono, sin conexión.
- **Descripción completa:**

  > EntropIA es una herramienta de campo para historiadores, archivistas e investigadores. Fotografiá documentos de varias páginas y objetos, grabá entrevistas con su consentimiento y describí cada fuente con una ficha.
  >
  > • Conserva siempre el original: las correcciones (recorte, perspectiva, orientación, filtros) se guardan como versión derivada y reversible.
  > • Corrección automática opcional con modelos livianos que funcionan en el teléfono; ante la duda, no recorta.
  > • Grabación robusta: sigue con la pantalla apagada y se recupera si la app se cierra.
  > • Sin cuentas, sin publicidad, sin nube: todo queda en tu teléfono hasta que exportás.
  > • Exportación en paquetes que se importan en EntropIA Lite y Pro.

- **Capturas:** al menos 2 capturas del teléfono (portada, lote con miniaturas, editor, ficha, Ajustes → Procesamiento).
- **Ícono:** 512 × 512 px.
- **Gráfico destacado:** 1024 × 500 px.

## 4. Antes de cada versión

- [ ] Subir `versionCode` (Tauri lo toma de `version` en `tauri.conf.json`).
- [ ] Todas las pruebas en verde (vitest, svelte-check, cargo, Kotlin).
- [ ] Probar el AAB en un teléfono con `bundletool` o desde la pista interna.
- [ ] Revisar `THIRD_PARTY_NOTICES.md` (ONNX Runtime MIT, modelos Apache-2.0).
