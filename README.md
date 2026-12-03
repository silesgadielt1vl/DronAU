# DronAU – App Android para DJI Tello (V5)

Kotlin, minSdk 26, UI 100% programática, paquete `com.dron.app`.

## Cómo usar
1. Descomprimí el zip y abrí la carpeta `DronAU` con Android Studio (File > Open). Esperá el Gradle Sync.
2. Si ya tenías la app instalada, desinstalala antes de correr esta versión (así se actualiza el ícono).
3. Prendé el Tello y conectá el celular a su Wi-Fi `TELLO-XXXXXX` (si Android avisa "sin internet", mantené la conexión). Desactivá los datos móviles.
4. En la app: **CONECTAR AL TELLO** → **INICIAR ANÁLISIS DE VIDEO** → **DESPEGAR** → **SEGUIMIENTO AUTOMÁTICO: ON**.

## Cambios en V5
- **Logo**: el logo del dron con Wi-Fi es ahora el ícono de la app (adaptativo + legacy) y aparece junto al título del panel.
- **Título**: "Dron v2.1" → **"Dron V5"** (versionName 5.0).
- **Video arreglado** (antes quedaba el fondo negro con el texto):
  - Ahora el receptor UDP del puerto 11111 y el decoder se abren **antes** de enviar `streamon`, para no perder el primer keyframe (antes se abrían después).
  - `TelloClient` junta los paquetes chicos SPS/PPS con el frame de video que sigue (antes se mandaban sueltos y el decoder los descartaba).
  - `H264VideoDecoder` ahora se configura con SPS/PPS del Tello (`csd-0`/`csd-1`) y un buffer de entrada de 1 MB (antes el buffer por defecto podía ser chico y descartaba frames).
  - La TextureView ya no se recorta con `clipToOutline` (podía no mostrar el video); ahora va con un pequeño margen dentro del marco redondeado.
  - Si llegan paquetes pero no hay imagen en 5 s, el decoder se reinicia solo una vez.
  - **Diagnóstico en pantalla**: mientras no hay imagen, el estado muestra "esperando video… paquetes: N". Si queda en 0 → no llega video por el Wi-Fi; si N sube y no hay imagen → problema de decodificación.
  - Errores del decoder se muestran en el estado en vez de fallar en silencio.
- Los comandos `rc` (10 Hz) ahora solo se envían cuando el dron está en vuelo (antes también en tierra y podían mezclar respuestas con `streamon`).
- Se reintenta `streamon` una vez si falla.

## Estructura
- `MainActivity.kt`: interfaz, estados, Wi-Fi (`requestNetwork` + `bindProcessToNetwork`).
- `TelloClient.kt`: UDP comandos (8889), `rc` en vuelo, video (11111).
- `H264VideoDecoder.kt`: MediaCodec H.264 → TextureView.
- `PersonTracker.kt`: ML Kit Pose Detection (con Face Detection de respaldo).
- `AutoFollowController.kt`: controlador proporcional (giro + altura, sin avanzar).
- `OverlayView.kt`: recuadro verde sobre la persona.

## Seguridad
Probá primero en un lugar amplio. Ante cualquier problema: ATERRIZAR o seguimiento en OFF. Si cerrás la app, el Tello aterriza solo a los ~15 s sin comandos.
