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
        assertEquals(VoiceAction.DISCONNECT, VoiceCommandManager.matchCommand(listOf("desconectar"))?.first)
        assertEquals(VoiceAction.DISCONNECT, VoiceCommandManager.matchCommand(listOf("desconectar tello"))?.first)
        assertEquals(VoiceAction.START_VIDEO, VoiceCommandManager.matchCommand(listOf("iniciar análisis"))?.first)
        assertEquals(VoiceAction.STOP_VIDEO, VoiceCommandManager.matchCommand(listOf("detener video"))?.first)
        assertEquals(VoiceAction.VIDEO_TOGGLE, VoiceCommandManager.matchCommand(listOf("video"))?.first)
        assertEquals(VoiceAction.TAKEOFF, VoiceCommandManager.matchCommand(listOf("Al infinito y más allá"))?.first)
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
    fun follow_personaCentradaADistanciaDeUnMetroDevuelveCeroEnLos4Ejes() {
        val ctrl = AutoFollowController()
        // Cuadro 240x180, centro (120, 90), alto 148 px (~82% = distancia ~1 metro)
        val cmd = ctrl.compute(rect(95, 16, 145, 164), 240, 180)
        assertEquals(0, cmd.lr)
        assertEquals(0, cmd.fb)
        assertEquals(0, cmd.ud)
        assertEquals(0, cmd.yaw)
    }

    @Test
    fun follow_personaLejosSeAcercaHastaUnMetroYSiEstaPegadaRetrocedeSuave() {
        val ctrl = AutoFollowController()
        // Persona centrada a ~2 metros (alto 90 px = 50% < 72%) -> debe AVANZAR (fb > 0)
        var cmd = FollowCommand(0, 0, 0, 0)
        repeat(20) {
            cmd = ctrl.compute(rect(95, 45, 145, 135), 240, 180)
        }
        assertTrue("Debe acercarse (fb > 0) cuando la persona está a ~2m (fue ${cmd.fb})", cmd.fb in 15..32)

        // Persona pegada al dron (alto 176 px = 98% > 92%) -> retrocede suave (fb < 0)
        ctrl.reset()
        repeat(20) {
            cmd = ctrl.compute(rect(80, 2, 160, 178), 240, 180)
        }
        assertTrue("Debe retroceder suave (fb < 0) solo si está pegada (fue ${cmd.fb})", cmd.fb in -15..-5)
    }

    @Test
    fun follow_desplazamientoDerechaYArribaGeneraYawLrYUpPositivos() {
        val ctrl = AutoFollowController()
        var cmd = FollowCommand(0, 0, 0, 0)
        repeat(20) {
            // Muy a la derecha y arriba (también verifica guarda de seguridad: no avanza si errX > 0.45)
            cmd = ctrl.compute(rect(210, 0, 240, 40), 240, 180)
        }
        assertTrue("up debe saturarse en <= 25 (fue ${cmd.ud})", cmd.ud in 24..25)
        assertTrue("yaw debe saturarse en <= 45 (fue ${cmd.yaw})", cmd.yaw in 44..45)
        assertTrue("lr debe acompañar a la derecha (fue ${cmd.lr})", cmd.lr in 20..22)
        assertEquals("No debe avanzar si el objetivo está muy de costado", 0, cmd.fb)
    }

    @Test
    fun follow_desplazamientoIzquierdaYAbajoGeneraSignosNegativos() {
        val ctrl = AutoFollowController()
        var cmd = FollowCommand(0, 0, 0, 0)
        repeat(20) {
            cmd = ctrl.compute(rect(0, 140, 30, 180), 240, 180)
        }
        assertTrue("up debe ser negativo al estar abajo (fue ${cmd.ud})", cmd.ud in -25..-24)
        assertTrue("yaw debe ser negativo al estar a la izquierda (fue ${cmd.yaw})", cmd.yaw in -45..-44)
        assertTrue("lr debe ser negativo al estar a la izquierda (fue ${cmd.lr})", cmd.lr in -22..-20)
    }

    @Test
    fun follow_perdidaDePersonaMantieneHasta800msYLuegoFrena() {
        val ctrl = AutoFollowController()
        val active = ctrl.compute(rect(200, 60, 240, 120), 240, 180, nowMs = 1000L)
        assertTrue(active.yaw > 0)

        // A los 500 ms (<= 800 ms) conserva la última velocidad
        val hold = ctrl.compute(null, 240, 180, nowMs = 1500L)
        assertEquals(active.yaw, hold.yaw)

        // A los 801 ms (> 800 ms) frena automáticamente a (0, 0, 0, 0)
        val timeout = ctrl.compute(null, 240, 180, nowMs = 1801L)
        assertEquals(FollowCommand(0, 0, 0, 0), timeout)

        // Reset también debe frenar inmediatamente
        ctrl.compute(rect(200, 60, 240, 120), 240, 180, nowMs = 2000L)
        ctrl.reset()
        val zero = ctrl.compute(null, 240, 180, nowMs = 2100L)
        assertEquals(FollowCommand(0, 0, 0, 0), zero)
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

        // SMS debe entrar en 1 solo segmento GSM-7 ASCII (<= 160 caracteres, sin tildes)
        val sms = rep.smsMessage()
        assertTrue("SMS debe ser <= 160 chars (fue ${sms.length})", sms.length <= 160)
        assertTrue("SMS debe ser ASCII puro", sms.all { it.code in 32..126 })
        assertTrue(sms.contains("https://maps.google.com/?q=-34.524102,-58.547218"))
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
