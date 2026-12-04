package com.dron.app

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.pose.PoseDetection
import com.google.mlkit.vision.pose.defaults.PoseDetectorOptions

/**
 * Detecta una persona con ML Kit.
 * El detector de objetos de ML Kit no tiene la etiqueta "Person", por eso se usa
 * Pose Detection (cuerpo) y, si no encuentra nada, Face Detection como respaldo.
 */
class PersonTracker {

    private val pose = PoseDetection.getClient(
        PoseDetectorOptions.Builder()
            .setDetectorMode(PoseDetectorOptions.STREAM_MODE)
            .build()
    )

    private val face = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .build()
    )

    /** Devuelve el Rect de la persona en coordenadas del bitmap, o null. */
    fun analyze(bmp: Bitmap, cb: (Rect?) -> Unit) {
        val img = InputImage.fromBitmap(bmp, 0)
        val w = bmp.width
        val h = bmp.height
        pose.process(img)
            .addOnSuccessListener { p ->
                val pts = p.allPoseLandmarks.filter { it.inFrameLikelihood > 0.5f }
                if (pts.size >= 5) {
                    var l = Float.MAX_VALUE
                    var t = Float.MAX_VALUE
                    var r = 0f
                    var b = 0f
                    for (pt in pts) {
                        l = minOf(l, pt.position.x)
                        t = minOf(t, pt.position.y)
                        r = maxOf(r, pt.position.x)
                        b = maxOf(b, pt.position.y)
                    }
                    val padX = (r - l) * 0.1f
                    val padY = (b - t) * 0.1f
                    cb(clamp(Rect((l - padX).toInt(), (t - padY).toInt(), (r + padX).toInt(), (b + padY).toInt()), w, h))
                } else {
                    faceFallback(img, w, h, cb)
                }
            }
            .addOnFailureListener { faceFallback(img, w, h, cb) }
    }

    private fun faceFallback(img: InputImage, w: Int, h: Int, cb: (Rect?) -> Unit) {
        face.process(img)
            .addOnSuccessListener { faces ->
                val f = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }
                cb(f?.let { clamp(Rect(it.boundingBox), w, h) })
            }
            .addOnFailureListener { cb(null) }
    }

    private fun clamp(r: Rect, w: Int, h: Int): Rect? {
        val out = Rect(
            r.left.coerceIn(0, w), r.top.coerceIn(0, h),
            r.right.coerceIn(0, w), r.bottom.coerceIn(0, h)
        )
        return if (out.width() > 4 && out.height() > 4) out else null
    }

    fun close() {
        try { pose.close() } catch (_: Exception) {}
        try { face.close() } catch (_: Exception) {}
    }
}
