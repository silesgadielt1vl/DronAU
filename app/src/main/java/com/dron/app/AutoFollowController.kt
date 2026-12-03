package com.dron.app

import android.graphics.Rect

/**
 * Controlador proporcional: gira (yaw) para centrar a la persona horizontalmente
 * y corrige la altura suavemente. Nunca avanza (forwardBack = 0).
 */
class AutoFollowController {

    private val kYaw = 70f
    private val maxYaw = 45
    private val kUp = 45f
    private val maxUp = 25
    private val deadX = 0.08f
    private val deadY = 0.15f
    private val lostTimeoutMs = 800L

    private var lastSeen = 0L
    private var sYaw = 0f
    private var sUp = 0f

    fun reset() {
        sYaw = 0f
        sUp = 0f
        lastSeen = 0L
    }

    /** Devuelve (upDown, yaw). */
    fun compute(box: Rect?, w: Int, h: Int): Pair<Int, Int> {
        val now = System.currentTimeMillis()
        if (box == null) {
            if (now - lastSeen > lostTimeoutMs) {
                sYaw = 0f
                sUp = 0f
            }
            return Pair(sUp.toInt(), sYaw.toInt())
        }
        lastSeen = now
        val errX = (box.exactCenterX() - w / 2f) / (w / 2f)
        val errY = (box.exactCenterY() - h / 2f) / (h / 2f)

        val targetYaw = if (kotlin.math.abs(errX) < deadX) 0f else (errX * kYaw).coerceIn(-maxYaw.toFloat(), maxYaw.toFloat())
        val targetUp = if (kotlin.math.abs(errY) < deadY) 0f else (-errY * kUp).coerceIn(-maxUp.toFloat(), maxUp.toFloat())

        sYaw += (targetYaw - sYaw) * 0.5f
        sUp += (targetUp - sUp) * 0.5f
        return Pair(sUp.toInt(), sYaw.toInt())
    }
}
