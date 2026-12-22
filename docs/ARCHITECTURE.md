# Arquitectura de 3DS2TV

```
 New 3DS XL (Luma3DS + NTR-HR)                         Chromecast con Google TV (APK 3DS2TV)
 ┌────────────────────────────┐   TCP 8000 (cmd 901,   ┌────────────────────────────────────────────┐
 │ NTR-HR  menú/ns.c          │◀── heartbeat) ─────────│ NtrSession (control thread)                │
 │ NTR-HR  nwm (encoder JPEG) │── UDP 8001 vídeo/audio▶│ NtrSession (udp thread, prio. máxima)      │
 │ Rosalina InputRedirection  │◀── UDP 4950 (20 B) ────│ InputRedirectionSender (60 Hz + al cambio) │
 └────────────────────────────┘                        └────────────────────────────────────────────┘
```

## Módulos

| Módulo | Tipo | Contenido | Tests |
|---|---|---|---|
| `:core` | Kotlin/JVM puro (sin Android) | `ntr/` protocolo (paquetes TCP, clasificador, reensamblador JPEG, buzón de frames, audio, downsample), `session/` máquina de estados y reconexión, `input/` Input Redirection + mapeos + sticks, `layout/` composición/rotación/cursor táctil, `settings/` modelo persistente | `core/src/test` (unitarios) |
| `:tools:mock-3ds-sender` | JVM, app de consola | `FakeNtrConsole`: servidor TCP NTR, vídeo JPEG con patrón de prueba, audio senoidal, receptor de Input Redirection, inyección de pérdidas/reordenación/cortes | `src/test`: integración real por loopback |
| `:app` | Android TV | Actividades, decodificador, renderizador, audio, captura de mandos | `src/androidTest`: end-to-end en emulador |

## Flujo de datos (vídeo)

1. **UDP thread** (`NtrSession.udpLoop`, `THREAD_PRIORITY_URGENT_DISPLAY` + `WifiLock` `WIFI_MODE_FULL_LOW_LATENCY` en API 29+):
   un único `DatagramSocket` (buffer acotado a **256 KiB** para evitar acumulación de frames viejos) abierto durante toda la
   sesión, filtra por IP de la consola, `PacketClassifier` separa vídeo JPEG / audio / RS / lossless.
2. **`JpegFrameAssembler`**: hasta 4 frames en vuelo con buffers preasignados; desenrolla el índice u8; un frame se
   entrega cuando están todos sus paquetes; al completar un frame se descartan los incompletos más antiguos de la misma
   pantalla (nunca se muestra un frame viejo después de uno nuevo).
3. **Descarte de pantallas ocultas + `FrameMailbox`**: en modos de pantalla única (`TOP_ONLY`/`BOTTOM_ONLY`) las tramas
   de la pantalla oculta no entran al decodificador (y con *Turbo pantalla única* se pide `priorityFactor = 0` a NTR-HR).
   `FrameMailbox` retiene como máximo **un frame pendiente por pantalla** (latencia acotada, sin colas que crezcan).
4. **`FrameDecoder`** (hilo propio `THREAD_PRIORITY_URGENT_DISPLAY`): validación rápida de cabecera SOF (`JpegHeader`,
   ~22–33 ns sin asignar) + `BitmapFactory.decodeByteArray` con `inBitmap` reutilizado en `RGB_565` (16-bit por defecto,
   mitad de ancho de banda que `ARGB_8888`, configurable a 32-bit).
5. **`ScreenBuffers`**: pool de bitmaps por pantalla desacoplado de vsync; el decodificador nunca bloquea ni escribe el
   bitmap en uso por la GPU.
6. **`StreamRenderer`** (`HandlerThread`): en `RenderSyncMode.IMMEDIATE` (por defecto) dibuja al llegar el frame, pero
   **nunca con otro frame aún en la cola del compositor** (`FramePacer` + `SurfaceView.applyTransactionToFrame`, Android 14+;
   en versiones anteriores, con dos pantallas va al ritmo del vsync). `VSYNC_LOW_LATENCY` hace 1 dibujado por ciclo vía `Choreographer`. `lockHardwareCanvas`,
   `Surface.setFrameRate(60f)` en API 30+, matrices cacheadas por pantalla sin asignaciones por frame.
   `Paint.isFilterBitmap` = nearest (píxel) o bilineal.

Métricas (`StreamStats`): FPS recibidos por pantalla, FPS mostrados (presentaciones con al menos un frame nuevo),
bitrate, % de frames incompletos, descartados, errores de decodificación, tiempo de decodificación, tiempo
recepción→pantalla (en Android 14+ hasta que el compositor toma el frame; antes solo hasta publicarlo) y estado vivo del canal TCP (HUD compacto de 1 línea o completo con checklist).

## Sesión y reconexión (`NtrSession`)

```
DISCONNECTED → CONNECTING → CONNECTED (901 enviado) → STREAMING
                    │              │ sin vídeo 3 s → reenvía 901; 8 s → NO_VIDEO → backoff
                    │              └ RS/Lossless detectado → ERROR (mensaje)
                    └ TCP falla → RECONNECTING (1, 2, 4, 8 s…) → ERROR tras N intentos
STREAMING → (3 s sin vídeo) → RECONNECTING → CONNECTING …
Modo pasivo: SEARCHING ⇄ STREAMING (sin TCP; aprende la IP de la consola del primer paquete)
```
Si el canal TCP cae pero el vídeo sigue llegando (p. ej. parche NFC de NTR-HR), la sesión continúa y marca la caída en
diagnóstico. `updateRequest()` despierta inmediatamente al hilo de control para reenviar el 901 en caliente (e intenta
reabrir TCP de forma silenciosa sin cortar el vídeo si el canal se había cerrado). Al recuperarse la red Wi-Fi,
`reconnectNow()` salta la espera de backoff.

## Entrada

`GamepadTracker` (Android) → `PadSnapshot` (independiente de Android) → `InputMapper` (mapa + deadzone +
sensibilidad + cursor) → `InputFrame` → `InputRedirectionSender` (paquete UDP reutilizado sin asignaciones, prioridad urgente).

- Un único mando activo (el preferido o el primero que pulse algo); los demás se ignoran.
- Al desconectarse el mando activo, abrir el menú, pausar la actividad o salir: estado neutro inmediato.
- Acciones de la app por flanco: abrir menú (L3 por defecto, Select+Start 1 s evaluado a 60 Hz, BACK del mando de TV) y cursor táctil (R3).
- Cursor táctil: `TouchCursor` guarda la posición en coordenadas **nativas** de la pantalla inferior (320×240); el
  movimiento del stick se interpreta en direcciones de la TV y se convierte con la inversa de la rotación, de modo que
  las coordenadas enviadas son correctas con cualquier rotación/escala/posición.

## Audio

Paquetes tipo 4 → `AudioSequencer` (elimina redundancia, cuenta pérdidas, inserta silencio acotado) → `AudioPlayer`
(buffer circular preasignado de 32 frames escrito sin bloqueo desde el hilo UDP + hilo dedicado `THREAD_PRIORITY_URGENT_AUDIO`
con `AudioTrack` 32728 Hz estéreo baja latencia, recuperación automática ante `ERROR_DEAD_OBJECT` y descarte si la cola
supera 110 ms). El hilo de vídeo nunca se bloquea por el audio.

## Persistencia

`AppSettings` (core) serializa a clave/valor; en Android se guarda en `SharedPreferences` (`settings`). Valores
corruptos vuelven al valor por defecto o se acotan (probado).

## Decisiones

- Sin NDK: JPEG lo decodifica libjpeg-turbo del sistema vía Skia; medir en hardware antes de optimizar más.
- Sin AndroidX en la app (solo en tests instrumentados) ni servicios de Google: APK ~1 MB, 100 % local.
- Sin Google Cast: el Chromecast ejecuta la app receptora.
