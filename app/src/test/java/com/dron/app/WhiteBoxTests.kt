package com.dron.app

import android.graphics.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pruebas unitarias de caja blanca (cobertura de ramas, valores límite y regresión de defectos)
 * sobre los módulos críticos de lógica de DronAU V5:
 * - VoiceCommandManager (normalización, precedencia, fronteras de palabra y negaciones)
 * - AutoFollowController (zonas muertas, ganancias, saturación, suavizado, eje Y invertido y timeout)
 * - TelloClient (parseo de telemetría UDP 8890, detección de NAL H.264 3/4 bytes y límites RC)
 * - DisconnectReport (formato de coordenadas GPS, URL de Google Maps y telemetría)
 */
class WhiteBoxTests {

    // =========================================================================
    // 1. VoiceCommandManager - Caja Blanca (ramas, prioridades y seguridad)
    // =========================================================================

    @Test
    fun voice_normalize_eliminaAcentosMayusculasYSignos() {
        assertEquals("analisis de video", VoiceCommandManager.normalize("  ¡ANÁLISIS   de  Video! "))
        assertEquals("seguimiento automatico", VoiceCommandManager.normalize("Seguimiento Automático."))
        assertEquals("", VoiceCommandManager.normalize("   !!!   "))
    }

    @Test
    fun voice_matchCommand_cubreTodosLosBotones() {
        assertEquals(VoiceAction.CONNECT, VoiceCommandManager.matchCommand(listOf("conectar al tello"))?.first)
        assertEquals(VoiceAction.START_VIDEO, VoiceCommandManager.matchCommand(listOf("iniciar análisis"))?.first)
        assertEquals(VoiceAction.STOP_VIDEO, VoiceCommandManager.matchCommand(listOf("detener video"))?.first)
        assertEquals(VoiceAction.VIDEO_TOGGLE, VoiceCommandManager.matchCommand(listOf("video"))?.first)
        assertEquals(VoiceAction.TAKEOFF, VoiceCommandManager.matchCommand(listOf("despegar"))?.first)
        assertEquals(VoiceAction.LAND, VoiceCommandManager.matchCommand(listOf("aterrizar"))?.first)
        assertEquals(VoiceAction.FOLLOW_ON, VoiceCommandManager.matchCommand(listOf("activar seguimiento"))?.first)
        assertEquals(VoiceAction.FOLLOW_OFF, VoiceCommandManager.matchCommand(listOf("desactivar seguimiento"))?.first)
        assertEquals(VoiceAction.FOLLOW_TOGGLE, VoiceCommandManager.matchCommand(listOf("seguimiento automático"))?.first)
        assertEquals(VoiceAction.FULLSCREEN_TOGGLE, VoiceCommandManager.matchCommand(listOf("pantalla completa"))?.first)
        assertEquals(VoiceAction.FULLSCREEN_EXIT, VoiceCommandManager.matchCommand(listOf("salir de pantalla completa"))?.first)
    }

    @Test
    fun voice_matchCommand_respetaPrecedenciaDeFrasesCompuestas() {
        // "salir de pantalla completa" contiene "pantalla completa" -> debe ganar FULLSCREEN_EXIT
        assertEquals(
            VoiceAction.FULLSCREEN_EXIT,
            VoiceCommandManager.matchCommand(listOf("Salir de pantalla completa"))?.first
        )
        // "detener seguimiento" contiene "seguimiento" -> debe ganar FOLLOW_OFF
        assertEquals(
            VoiceAction.FOLLOW_OFF,
            VoiceCommandManager.matchCommand(listOf("detener seguimiento"))?.first
        )
        // "detener análisis de video" contiene "análisis de video" -> debe ganar STOP_VIDEO
        assertEquals(
            VoiceAction.STOP_VIDEO,
            VoiceCommandManager.matchCommand(listOf("detener análisis de video"))?.first
        )
    }

    @Test
    fun voice_matchCommand_usaHipotesisAlternativaSiPrimeraNoCoincide() {
        val result = VoiceCommandManager.matchCommand(listOf("hola dron", "despegar ahora"))
        assertNotNull(result)
        assertEquals(VoiceAction.TAKEOFF, result?.first)
        assertEquals("despegar ahora", result?.second)
    }

    @Test
    fun voice_matchCommand_evitaFalsosPositivosPorSubcadenaYNegaciones() {
        // Regresión de seguridad: subcadenas dentro de otras palabras NO deben activar botones
        assertNull(VoiceCommandManager.matchCommand(listOf("desconectar")))
        assertNull(VoiceCommandManager.matchCommand(listOf("conseguir")))
        assertNull(VoiceCommandManager.matchCommand(listOf("trabajar")))
        assertNull(VoiceCommandManager.matchCommand(listOf("no despegar")))
        assertNull(VoiceCommandManager.matchCommand(listOf("no volar")))
        assertNull(VoiceCommandManager.matchCommand(listOf("no aterrizar")))
        assertNull(VoiceCommandManager.matchCommand(listOf("", "   ")))
    }

    // =========================================================================
    // 2. AutoFollowController - Caja Blanca (ecuaciones, límites y timeout)
    // =========================================================================

    private fun rect(l: Int, t: Int, r: Int, b: Int): Rect {
        // En unit tests de JVM (isReturnDefaultValues=true), asignamos campos públicos directamente
        return Rect().apply { left = l; top = t; right = r; bottom = b }
    }

    @Test
    fun follow_personaCentradaDentroDeZonaMuertaDevuelveCero() {
        val ctrl = AutoFollowController()
        // Cuadro 320x240, centro exacto (160, 120)
        val (up, yaw) = ctrl.compute(rect(140, 90, 180, 150), 320, 240)
        assertEquals(0, up)
        assertEquals(0, yaw)
    }

    @Test
    fun follow_desplazamientoDerechaYArribaGeneraYawPositivoYUpPositivo() {
        val ctrl = AutoFollowController()
        // Persona muy a la derecha (cx=300 -> errX=+0.875 -> targetYaw=45 clamped)
        // y muy arriba (cy=20 -> errY=-0.833 -> targetUp=+25 clamped)
        // Con suavizado del 50% en primer cuadro: up ~ 12, yaw ~ 22
        val (up1, yaw1) = ctrl.compute(rect(280, 0, 320, 40), 320, 240)
        assertTrue("up1 debe ser positivo al estar arriba (fue $up1)", up1 > 0)
        assertTrue("yaw1 debe ser positivo al estar a la derecha (fue $yaw1)", yaw1 > 0)

        // Tras varios ciclos converge al límite máximo (maxUp=25, maxYaw=45) sin pasarse
        var up = up1
        var yaw = yaw1
        repeat(20) {
            val out = ctrl.compute(rect(280, 0, 320, 40), 320, 240)
            up = out.first
            yaw = out.second
        }
        assertTrue("up debe saturarse en <= 25 (fue $up)", up in 24..25)
        assertTrue("yaw debe saturarse en <= 45 (fue $yaw)", yaw in 44..45)
    }

    @Test
    fun follow_desplazamientoIzquierdaYAbajoGeneraSignosNegativos() {
        val ctrl = AutoFollowController()
        var up = 0
        var yaw = 0
        repeat(20) {
            val out = ctrl.compute(rect(0, 200, 40, 240), 320, 240)
            up = out.first
            yaw = out.second
        }
        assertTrue("up debe ser negativo al estar abajo (fue $up)", up in -25..-24)
        assertTrue("yaw debe ser negativo al estar a la izquierda (fue $yaw)", yaw in -45..-44)
    }

    @Test
    fun follow_perdidaDePersonaMantieneHasta800msYLuegoFrena() {
        val ctrl = AutoFollowController()
        val (_, yawActive) = ctrl.compute(rect(280, 100, 320, 140), 320, 240, nowMs = 1000L)
        assertTrue(yawActive > 0)

        // A los 500 ms (<= 800 ms) conserva la última velocidad
        val (_, yawHold) = ctrl.compute(null, 320, 240, nowMs = 1500L)
        assertEquals(yawActive, yawHold)

        // A los 801 ms (> 800 ms) frena automáticamente a (0, 0)
        val (upTimeout, yawTimeout) = ctrl.compute(null, 320, 240, nowMs = 1801L)
        assertEquals(0, upTimeout)
        assertEquals(0, yawTimeout)

        // Reset también debe frenar inmediatamente
        ctrl.compute(rect(280, 100, 320, 140), 320, 240, nowMs = 2000L)
        ctrl.reset()
        val (upZero, yawZero) = ctrl.compute(null, 320, 240, nowMs = 2100L)
        assertEquals(0, upZero)
        assertEquals(0, yawZero)
    }

    // =========================================================================
    // 3. TelloClient - Caja Blanca (telemetría 8890, NAL H.264, límites RC)
    // =========================================================================

    @Test
    fun tello_parseState_extraeBateriaYAlturaEIgnoraDatosMalFormados() {
        val client = TelloClient(null)
        client.parseState("pitch:0;roll:-1;yaw:12;h:135;bat:78;baro:10.2;\r\n")
        assertEquals(78, client.lastBattery)
        assertEquals(135, client.lastHeightCm)

        // Trama corrupta no debe sobrescribir valores válidos ni lanzar excepción
        client.parseState("sinDosPuntos;:vacio;bat:abc;h:nan;")
        assertEquals(78, client.lastBattery)
        assertEquals(135, client.lastHeightCm)
    }

    @Test
    fun tello_nalType_detectaCodigosDeInicio3y4BytesYDescartaInvalidos() {
        val client = TelloClient(null)
        // 4-byte start code + SPS (0x67 -> 7)
        assertEquals(7, client.nalType(byteArrayOf(0, 0, 0, 1, 0x67, 0x4d)))
        // 4-byte start code + PPS (0x68 -> 8)
        assertEquals(8, client.nalType(byteArrayOf(0, 0, 0, 1, 0x68, 0xee.toByte())))
        // 3-byte start code + IDR keyframe (0x65 -> 5)
        assertEquals(5, client.nalType(byteArrayOf(0, 0, 1, 0x65, 0x88.toByte(), 0x00)))
        // Buffer muy corto (<= 5 bytes) -> -1
        assertEquals(-1, client.nalType(byteArrayOf(0, 0, 0, 1, 0x67)))
        // Sin código de inicio válido -> -1
        assertEquals(-1, client.nalType(byteArrayOf(1, 2, 3, 4, 5, 6)))
    }

    @Test
    fun tello_setRc_noFallaConValoresFueraDeRango() {
        val client = TelloClient(null)
        // Verifica coerceIn(-100, 100) sin excepciones en extremos
        client.setRc(-500, 500, -101, 101)
        client.setRc(0, 0, 0, 0)
    }

    // =========================================================================
    // 4. DisconnectReport (GPS) - Caja Blanca (formato y casos nulos)
    // =========================================================================

    @Test
    fun gps_disconnectReport_conCoordenadasFormateaPuntoDecimalYMapa() {
        val rep = DisconnectReport(
            reason = "Se perdió la conexión Wi-Fi con el dron",
            latitude = -34.524102,
            longitude = -58.547218,
            accuracyMeters = 5.4f,
            timestampText = "04/12/2026 16:00:00",
            battery = 62,
            heightCm = 110,
            smsSentTo = "+5491112345678",
            smsError = null
        )
        assertEquals("-34.524102, -58.547218", rep.coordsText())
        assertEquals("https://maps.google.com/?q=-34.524102,-58.547218", rep.mapsUrl())
        val msg = rep.shareMessage()
        assertTrue(msg.contains("Coordenadas GPS: -34.524102, -58.547218"))
        assertTrue(msg.contains("Precisión: ±5 m"))
        assertTrue(msg.contains("Batería: 62% | Altura: 110 cm"))
    }

    @Test
    fun gps_disconnectReport_sinSenalGpsManejaNulosCorrectamente() {
        val rep = DisconnectReport(
            reason = "El dron dejó de responder",
            latitude = null,
            longitude = null,
            accuracyMeters = null,
            timestampText = "04/12/2026 16:01:00",
            battery = null,
            heightCm = null,
            smsSentTo = null,
            smsError = null
        )
        assertEquals("Sin señal GPS", rep.coordsText())
        assertNull(rep.mapsUrl())
        assertTrue(rep.shareMessage().contains("no disponibles"))
    }
}
