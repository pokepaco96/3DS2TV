# Contexto de continuación para Claude (3DS2TV)

Este documento resume todos los cambios aplicados sobre el snapshot de la rama `claude/new-session-8fkcky` (v0.1.0, tras los hallazgos #18–#20 de la primera prueba real en Chromecast Android 14).

> **Importante para el primer paso en Claude:** los cambios se hicieron en un equipo Windows sin JDK 17 ni Android SDK locales (solo validación estática de XML, recursos `R.color`/`R.drawable`, imports y APIs `minSdk 24`). **Ejecuta primero la suite completa de Gradle** antes de añadir nuevas features:
> ```bash
> ./gradlew --no-daemon :core:test :tools:mock-3ds-sender:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest
> ```

---

## 1. Resumen de objetivos aplicados

1. **Reducir lag y aumentar FPS** en New 3DS XL + Chromecast con Google TV:
   - Renderizado alineado a VSync con `Choreographer` en un `HandlerThread` (`RenderSyncMode.VSYNC_LOW_LATENCY`, por defecto) para combinar pantalla superior + inferior en un único dibujado por ciclo de 16,6 ms y evitar que el *triple-buffering* de SurfaceFlinger acumule 16–33 ms de cola oculta; sugiere 60 Hz vía `Surface.setFrameRate(60f)` en API 30+.
   - `WifiManager.WifiLock` en modo baja latencia (`WIFI_MODE_FULL_LOW_LATENCY` API 29+, `WIFI_MODE_FULL_HIGH_PERF` API 24–28) con permiso `WAKE_LOCK`.
   - Decodificación rápida `RGB_565` (16-bit por defecto, conmutable a `ARGB_8888`) con `inBitmap` reutilizado y prioridades reales de hilo Linux (`Process.THREAD_PRIORITY_URGENT_DISPLAY` en red UDP, decodificador, renderizador e Input Redirection).
   - **Turbo en pantalla única** (`autoSingleScreenPriority = true`): en `ViewMode.TOP_ONLY` / `BOTTOM_ONLY`, `AppSettings.remotePlayRequest()` pide automáticamente `priorityFactor = 0` para la pantalla visible; además `StreamActivity.onVideoFrame` evita decodificar tramas de la pantalla oculta.
   - **Perfiles rápidos de rendimiento** (`StreamPreset`: `LOW_LATENCY` Q65/10 Mbps/x2, `BALANCED` Q75/12 Mbps/x2 como nuevo default, `HIGH_QUALITY` Q85/16 Mbps/x1, `CUSTOM`).
   - Buffer UDP del kernel reducido de `384 KiB` a `256 KiB` y eliminación de asignaciones por paquete/métrica (`InputRedirectionSender`, `RunningAverage`).
2. **Estabilidad, audio y controles**:
   - `AudioPlayer` desacoplado del hilo UDP con buffer circular preasignado (32 frames PCM), hilo dedicado `THREAD_PRIORITY_URGENT_AUDIO`, *priming* reducido a 30 ms y autorrecuperación automática si `AudioTrack.write` devuelve error negativo (p. ej. `ERROR_DEAD_OBJECT` al cambiar salida HDMI/BT).
   - `NtrSession` expone `controlConnected`, registra `diagnostics.tcpDroppedDuringStream`, despierta de inmediato con `updateRequest()` / `reconnectNow()`, reintenta reconectar TCP 8000 silenciosamente sin cortar el vídeo al cambiar ajustes con TCP caído y notifica fallos vía `Listener.onControlUpdateFailed`.
   - `StreamActivity`: reconexión automática al volver el Wi-Fi (`onAvailable` tras `onLost`), corrección del combo `Select + Start` (1 s) evaluado en `tick` (y en el probador de `ControllerActivity`), bloqueo de ejes analógicos mientras el panel de estado/error es visible y restauración del modo inmersivo en `onWindowFocusChanged`.
3. **Rediseño de la interfaz para Android TV (10 pies) y UX de IP**:
   - Tema oscuro moderno (`#0A0E17` → `#111827`), foco animado con escala y borde cian (`#38BDF8`), botones CTA de alto contraste, filas de 2 columnas (`Título + subtítulo` / `◀ Valor ▶` o píldoras `● ACTIVADO` / `○ DESACTIVADO`), tarjetas de navegación con iconos, insignias en vivo de red/mando, chips de IPs recientes (hasta 4), HUD de 3 modos (*Desactivado* / *Compacto 1 línea* / *Completo + checklist*) y tarjetas paso a paso desplazables con D-pad en `HelpActivity`.
   - Prefijo de IP prerrellenado por defecto (`Ipv4.defaultPrefix`: primeros 3 octetos de la LAN privada del Chromecast o `192.168.1.` como respaldo), cursor al final y totalmente editable; en Modo Pasivo, dejar solo el prefijo permite aprender la IP automáticamente sin error de validación.

---

## 2. Inventario de archivos modificados y creados

### Módulo `:core`
- `core/src/main/kotlin/com/threedstwo/tv/core/settings/AppSettings.kt` — añadidos `ColorFormat`, `RenderSyncMode`, `StreamPreset` (`SELECTABLE`), `recentIps`, `autoSingleScreenPriority`, `hudCompact`, `activePreset()`, `withPreset()`, `recentIpList()`, `rememberConsoleIp()`, y lógica de `priorityFactor = 0` en pantalla única dentro de `remotePlayRequest()`.
- `core/src/main/kotlin/com/threedstwo/tv/core/session/NtrSession.kt` — `controlConnected`, `onThreadStart`, `Listener.onControlUpdateFailed`, `reconnectNow()`, despertar inmediato en `updateRequest()`, reconexión TCP silenciosa bajo demanda desde `monitorWithoutControl()`, `UDP_RECEIVE_BUFFER = 256 * 1024`.
- `core/src/main/kotlin/com/threedstwo/tv/core/session/SessionDiagnostics.kt` — `tcpDroppedDuringStream` + evaluación en `ConnectionChecklist`.
- `core/src/main/kotlin/com/threedstwo/tv/core/session/StreamStats.kt` — `framesCompleted`, `controlConnected`, `incompletePercent`, `RunningAverage.average()` sin asignaciones.
- `core/src/main/kotlin/com/threedstwo/tv/core/input/InputRedirectionSender.kt` — reutilización de un único `DatagramPacket` + hook `onThreadStart`.
- `core/src/main/kotlin/com/threedstwo/tv/core/util/Ipv4.kt` — `FALLBACK_PREFIX = "192.168.1."` y `defaultPrefix(localIp)`.
- `core/src/test/kotlin/com/threedstwo/tv/core/SettingsTest.kt` — nuevos tests para presets, `autoSingleScreenPriority`, `recentIps`, valores corruptos de nuevos ajustes y `Ipv4.defaultPrefix`.
- `core/src/test/kotlin/com/threedstwo/tv/core/ConnectionChecklistTest.kt` — nuevo test `tcpDroppedMidStreamWarnsThatSettingsDoNotApply`.

### Módulo `:app`
- `app/src/main/AndroidManifest.xml` — añadido `<uses-permission android:name="android.permission.WAKE_LOCK" />`.
- `app/src/main/java/com/threedstwo/tv/stream/ScreenBuffers.kt` — `acquire()` acepta `Bitmap.Config` y valida `b.config == config && !b.isRecycled`.
- `app/src/main/java/com/threedstwo/tv/stream/FrameDecoder.kt` — `colorFormat` en caliente (`RGB_565` / `ARGB_8888`) y `THREAD_PRIORITY_URGENT_DISPLAY`.
- `app/src/main/java/com/threedstwo/tv/stream/StreamRenderer.kt` — `HandlerThread` + `Choreographer` (`RenderSyncMode.VSYNC_LOW_LATENCY` / `IMMEDIATE`), `Surface.setFrameRate(60f)` en API 30+, coalescing de pantallas.
- `app/src/main/java/com/threedstwo/tv/stream/AudioPlayer.kt` — ring buffer preasignado (32 frames), hilo dedicado `THREAD_PRIORITY_URGENT_AUDIO`, `primeMs = 30`, recuperación automática ante errores negativos de `AudioTrack.write`.
- `app/src/main/java/com/threedstwo/tv/ui/Ui.kt` — kit TV 10 pies renovado (`attachTvFocus`, `pageHeader`, `primaryButton`, `card`, `chip`, `navCard`, `pill`, `OptionList` de 2 columnas con badges).
- `app/src/main/java/com/threedstwo/tv/MainActivity.kt` — dashboard TV renovado, badges en vivo de red/mando, chips de IPs recientes, prefijo IP `192.168.1.` / subred local, selector rápido de perfil y modo.
- `app/src/main/java/com/threedstwo/tv/StreamActivity.kt` — `WifiLock`, prioridades de hilo, descarte de decodificación de pantallas ocultas, `onControlUpdateFailed`, reconexión Wi-Fi automática, fix `Select+Start 1 s`, bloqueo de ejes con panel de estado, HUD compacto/completo, menú lateral translúcido con estado TCP/FPS en vivo.
- `app/src/main/java/com/threedstwo/tv/SettingsActivity.kt` — nueva sección *Rendimiento y baja latencia*, selector HUD 3 modos y nueva UI.
- `app/src/main/java/com/threedstwo/tv/ControllerActivity.kt` — fix del timer `Select+Start 1 s` en el probador y nueva UI.
- `app/src/main/java/com/threedstwo/tv/DiagnosticsActivity.kt` — nueva UI y reporte extendido con perfil, colorFormat, syncMode y turbo pantalla única.
- `app/src/main/java/com/threedstwo/tv/HelpActivity.kt` — tarjetas numeradas enfocables con D-pad (corrige salto inicial al fondo).

### Recursos Android (`app/src/main/res/`)
- Modificados: `values/colors.xml`, `values/themes.xml`, `drawable/panel_bg.xml`, `drawable/row_bg.xml`.
- Nuevos: `drawable/app_bg.xml`, `drawable/card_bg.xml`, `drawable/cta_bg.xml`, `drawable/chip_bg.xml`, `drawable/input_bg.xml`, `drawable/hud_bg.xml`, `drawable/pill_value_bg.xml`, `drawable/pill_on_bg.xml`, `drawable/pill_off_bg.xml`, `drawable/badge_warn.xml`, `drawable/badge_err.xml`.

### Módulo `:tools:mock-3ds-sender` y Docs
- `tools/mock-3ds-sender/src/test/kotlin/com/threedstwo/tv/mock/SessionRobustnessTest.kt` — nuevos tests `updateRequestReconnectsTcpAfterMidStreamDrop` y `updateRequestWithoutTcpNotifiesFailureWithoutStoppingVideo`.
- `docs/ARCHITECTURE.md` — actualizado al pipeline actual.
- `docs/HANDOFF_CLAUDE.md` — este documento.

---

## 3. Contexto del usuario y próximos pasos recomendados

1. **Compilar y pasar CI**: verificar `:core:test`, `:tools:mock-3ds-sender:test`, `:app:testDebugUnitTest`, `:app:lintDebug`, `:app:assembleDebug` y el test instrumentado en emulador Android TV (`StreamEndToEndTest`).
2. **Confirmar versión real en la New 3DS del usuario**: el usuario comentó que al abrir BootNTRSelector le arranca automáticamente un modo sin saber cuál es. Antes de perseguir más optimizaciones de protocolo (como Reliable Stream KCP+FEC), confirmar si realmente tiene **NTR-HR** (menú `X+Y` muestra `Remote Play`) o **NTR 3.6 clásico** (lo que explicaría el lag alto y TCP 8000 rechazado en la prueba anterior).
3. **Medición real con HUD compacto**: probar el nuevo APK en el Chromecast (Android 14) anotando `TOP/BOT/TV fps`, `Mbps`, `dec ms`, `disp ms`, `perd %` y `TCP OK` en [HARDWARE_VALIDATION.md](HARDWARE_VALIDATION.md).
