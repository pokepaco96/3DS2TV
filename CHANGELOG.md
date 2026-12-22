# Changelog

## [Sin publicar] — latencia de presentación

### Corregido
- **2–3 refrescos de retraso permanente con las dos pantallas** (v0.1.0): se publicaban más frames de los que la TV muestra y se acumulaban en la cola del compositor. En Android 14+ ahora nunca espera más de uno (`FramePacer`), tampoco en el modo VSync, que podía quedarse con un frame atascado. En versiones anteriores el retraso se reduce, pero aún puede quedar un frame de más a ratos.
- «Recepción→pantalla» no medía hasta la pantalla. En Android 14+ incluye ya la cola del compositor; en versiones anteriores se rotula «Recepción→publicado».
- «Reconectar ahora» podía acabar en error porque Android aún no había liberado el puerto UDP.
- La calidad adaptativa no reaccionaba al ≈10 % de pérdidas medido en hardware (umbral 12 % → 8 %).

### Cambiado
- Se pide el modo juego de la TV por HDMI (ALLM, Android 11+).
- Perfiles a 16/16/18 Mbps (antes 10/12/16): NTR-HR reparte los paquetes según el QoS, y uno bajo alarga cada frame. Las instalaciones existentes toman los valores nuevos salvo en «Personalizado».

### Herramientas
- `DisplayLatencyTest`: latencia «enviado→visible» de caja negra en emulador Android TV (API 31 y 34).

## [Sin publicar] — rama `claude/ultra-low-latency` (desde `db91d9e`)

### Corregido
- Un frame antiguo que llegaba completo después de uno más nuevo se mostraba (salto atrás). Ahora "gana el más reciente" por pantalla, tolerando el reinicio del contador de NTR-HR.
- Las estadísticas de "Última sesión" se capturaban después de liberar la sesión (0 kbit/s, "sin IP de consola").
- Un cambio de ajustes podía perderse sin llegar a la consola (carrera en `pendingRequest`).
- Cerrar la sesión bloqueaba el hilo principal hasta ~1,5 s; callbacks de sesiones viejas podían afectar a la nueva.
- "Píxel perfecto" no era entero con tamaños de pantalla personalizados; orígenes en medio píxel.
- Un JPEG con cabecera corrupta podía provocar una reserva de memoria enorme en la ruta de reserva del decodificador.
- Audio: escrituras parciales sin contabilizar; tras un cambio de salida (HDMI) el audio quedaba mudo para siempre.

### Rendimiento / latencia
- Sticks y gatillos sin el lote de eventos por vsync de Android (`requestUnbufferedDispatch`, Android 11+).
- Validación JPEG de 22–33 ns antes de decodificar (una sola decodificación por frame).
- Perfiles Ultra baja latencia / Equilibrado / Calidad y calidad JPEG adaptativa con histéresis.
- Sin asignaciones por frame en el render (matrices cacheadas).
- Métricas p50/p95 de decodificación, dibujo, recepción→pantalla y mando→envío en el HUD; estado del ajuste realmente enviado a NTR-HR.

### Herramientas
- Benchmarks JVM reproducibles (`-Pbench`) y paso informativo en CI.
- `mock-3ds-sender`: ids de frame por pantalla reiniciados en cada 901 (como NTR-HR), semilla, jitter, corrupción, TCP lento, TCP descartado.

## 0.1.0 — primera build candidata (`36e8dca`, `7dbc806`)
Ver `docs/CONTINUATION_AUDIT.md` y `docs/HARDWARE_VALIDATION.md`.
