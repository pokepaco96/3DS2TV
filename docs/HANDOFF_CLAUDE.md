# Estado consolidado post-fusión (`claude/ultra-low-latency` + UI Android TV + auditoría)

Este documento resume la limpieza y correcciones aplicadas tras auditar la fusión de la rama `claude/ultra-low-latency` con el rediseño de Android TV.

## Correcciones aplicadas tras la auditoría
1. **Unificación de perfiles (`PerformanceProfile`)**: eliminado el enum duplicado `StreamPreset` y los selectores repetidos en `SettingsActivity` y `StreamActivity`. `PerformanceProfile` (`ULTRA_LOW_LATENCY` Q70/10 Mbps/audio ≤60 ms, `BALANCED` Q80/12 Mbps/≤100 ms, `QUALITY` Q90/16 Mbps/≤150 ms, `CUSTOM`) es ahora la única fuente de verdad en `MainActivity`, `SettingsActivity`, `StreamActivity`, `DiagnosticsActivity` y `LabControl`, con `SELECTABLE` para ciclar con D-pad sin quedar atascado en `CUSTOM`.
2. **Calidad adaptativa (`AdaptiveQuality` + `StreamActivity`)**:
   - `pushRequest(resetAdaptive = true)` resetea `AdaptiveQuality` al elegir perfil o calidad manual para que subir calidad tras una bajada automática surta efecto inmediato en NTR-HR.
   - `adaptQuality()` ahora exige `s.controlConnected`, evitando bucles de reintentos TCP fallidos y spam de toasts cuando TCP 8000 se cerró durante la emisión.
3. **`JpegFrameAssembler.isStale()`**: tras un reinicio de `CURRENT_FRAME_IDS` en NTR-HR (cambio de calidad), tolera saltos pequeños (`1..4`, frames perdidos) y paquetes entremezclados de frames previos sin reiniciar `staleRun` ni congelar 300 ms; sigue rechazando frames viejos descendentes.
4. **`RenderSyncMode.IMMEDIATE` por defecto**: prioriza la menor latencia *glass-to-glass* (los 5,9–7,5 ms medidos en Chromecast **no** eran *glass-to-glass*: faltaba la cola del compositor, ver `OPTIMIZATION.md`) manteniendo `VSYNC_LOW_LATENCY` (`Choreographer`) seleccionable en UI y en `LabControl` para pruebas A/B.
5. **Métricas, decodificador y `LabControl`**:
   - `StreamActivity.buildStats()` calcula `.percentiles()` una sola vez por ventana (3 ordenaciones en vez de 6 cada 500 ms).
   - `WindowStats.average()` ya no asigna `List<Double>`.
   - Eliminados imports sin usar de `RunningAverage` en `FrameDecoder` y `StreamRenderer`.
   - `FrameDecoder` registra `"cabecera inválida"` en lugar de `65535x65535` cuando `JpegHeader.dimensions()` devuelve `INVALID`.
   - `LabControl` y `LabControlReceiver` admiten `--es color`, `--es sync`, `--es turbo` y `--es hud_compact` y los exportan en `latest.json`.
   - `Locale.US` explícito en `.format()` en `StreamActivity` y `LabControl`.

## Verificación recomendada en CI / equipo con JDK 17 + Android SDK 35
```bash
./gradlew --no-daemon :core:test :tools:mock-3ds-sender:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest
```
