# tauri-plugin-capture

Field capture for EntropIA App: long audio recording on Android (AAC-LC in
ADTS, survives an unexpected close) plus the page editor (crop, straighten,
rotate) and thumbnails.

## Tests

JVM unit tests for the pure logic (`AdtsRecovery.scanBytes`, `EditMath`):

```sh
cd apps/mobile/src-tauri/gen/android
ANDROID_HOME=$HOME/Android/Sdk ./gradlew :tauri-plugin-capture:testDebugUnitTest
```

The cases mirror `scripts/adts-info.py --self-test` and the Vitest suite
`apps/mobile/src/lib/image-edit.test.ts` — keep the three files in sync by
hand. No Robolectric: the tested code has no Android dependencies.
