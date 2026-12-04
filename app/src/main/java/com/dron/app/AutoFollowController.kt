package com.dron.app

import android.graphics.Rect
import kotlin.math.abs

data class FollowCommand(
    val lr: Int,
    val fb: Int,
    val ud: Int,
    val yaw: Int
)

/**
 * Controlador proporcional de seguimiento completo en 4 ejes:
 * - yaw: gira para centrar a la persona horizontalmente
 * - lr: acompaña lateralmente si se desplaza a los costados
 * - fb: avanza cuando la persona se aleja (caja chica) y retrocede si se acerca demasiado (caja grande)
 * - ud: corrige suavemente la altura
 */
class AutoFollowController {

    private val kYaw = 65f
    private val maxYaw = 45
    private val kLr = 28f
    private val maxLr = 22
    private val kFb = 80f
    private val maxFbForward = 32
    private val maxFbBack = 15
    private val kUp = 45f
    private val maxUp = 25

    private val deadX = 0.08f
    private val deadLr = 0.14f
    private val deadY = 0.15f
    // A ~1 metro en la cámara gran angular del Tello, el cuerpo/torso ocupa ~72%-92% del alto del cuadro
    private val targetHeightRatio = 0.82f
    private val deadDist = 0.10f
    private val lostTimeoutMs = 800L

    private var lastSeen = 0L
    private var sYaw = 0f
    private var sLr = 0f
    private var sFb = 0f
    private var sUp = 0f

    fun reset() {
        sYaw = 0f
        sLr = 0f
        sFb = 0f
        sUp = 0f
        lastSeen = 0L
    }

    /** Devuelve velocidades suavizadas (lr, fb, ud, yaw) en [-100, 100]. */
    fun compute(box: Rect?, w: Int, h: Int, nowMs: Long = System.currentTimeMillis()): FollowCommand {
        if (box == null) {
            if (nowMs - lastSeen > lostTimeoutMs) {
                sYaw = 0f
                sLr = 0f
                sFb = 0f
                sUp = 0f
            }
            return FollowCommand(sLr.toInt(), sFb.toInt(), sUp.toInt(), sYaw.toInt())
        }
        lastSeen = nowMs

        val cx = (box.left + box.right) * 0.5f
        val cy = (box.top + box.bottom) * 0.5f
        val errX = (cx - w / 2f) / (w / 2f)
        val errY = (cy - h / 2f) / (h / 2f)

        val boxHeight = (box.bottom - box.top).coerceAtLeast(0).toFloat()
        val heightRatio = if (h > 0) (boxHeight / h.toFloat()).coerceIn(0f, 1f) else targetHeightRatio
        val errDist = targetHeightRatio - heightRatio // > 0 persona lejos (avanzar), < 0 persona cerca (retroceder)

        val targetYaw = if (abs(errX) < deadX) 0f
        else (errX * kYaw).coerceIn(-maxYaw.toFloat(), maxYaw.toFloat())

        val targetLr = if (abs(errX) < deadLr) 0f
        else (errX * kLr).coerceIn(-maxLr.toFloat(), maxLr.toFloat())

        // Avanza para acercarse a ~1 m si la persona está lejos; solo retrocede suavemente si queda pegada (<0,7 m)
        val rawFb = if (abs(errDist) < deadDist) 0f
        else (errDist * kFb).coerceIn(-maxFbBack.toFloat(), maxFbForward.toFloat())
        val targetFb = if (rawFb > 0f && abs(errX) > 0.55f) 0f else rawFb

        val targetUp = if (abs(errY) < deadY) 0f
        else (-errY * kUp).coerceIn(-maxUp.toFloat(), maxUp.toFloat())

        sYaw += (targetYaw - sYaw) * 0.5f
        sLr += (targetLr - sLr) * 0.5f
        sFb += (targetFb - sFb) * 0.5f
        sUp += (targetUp - sUp) * 0.5f

        return FollowCommand(sLr.toInt(), sFb.toInt(), sUp.toInt(), sYaw.toInt())
    }
}
