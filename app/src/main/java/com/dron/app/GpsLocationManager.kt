package com.dron.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class DisconnectReport(
    val reason: String,
    val latitude: Double?,
    val longitude: Double?,
    val accuracyMeters: Float?,
    val timestampText: String,
    val battery: Int?,
    val heightCm: Int?
) {
    fun mapsUrl(): String? =
        if (latitude != null && longitude != null) {
            String.format(Locale.US, "https://maps.google.com/?q=%.6f,%.6f", latitude, longitude)
        } else null

    fun coordsText(): String =
        if (latitude != null && longitude != null) {
            String.format(Locale.US, "%.6f, %.6f", latitude, longitude)
        } else "Sin señal GPS"

    fun shareMessage(): String = buildString {
        append("Última ubicación del dron\n")
        append("Motivo: ").append(reason).append('\n')
        append("Hora: ").append(timestampText).append("\n\n")
        if (latitude != null && longitude != null) {
            append(String.format(Locale.US, "Latitud: %.6f\n", latitude))
            append(String.format(Locale.US, "Longitud: %.6f\n", longitude))
            accuracyMeters?.let { append("Precisión: ±${it.toInt()} m\n") }
            append("Mapa: ").append(mapsUrl())
        } else {
            append("Ubicación GPS no disponible (activá la Ubicación del celular).")
        }
        if (battery != null || heightCm != null) {
            append("\n\n")
            val parts = mutableListOf<String>()
            battery?.let { parts.add("Batería: $it%") }
            heightCm?.let { parts.add("Altura: ${it} cm") }
            append("Última telemetría: ").append(parts.joinToString(" | "))
        }
    }
}

/**
 * Rastrea la ubicación GPS del teléfono de forma continua mientras se vuela
 * y, al desconectar o perder conexión con el dron, guarda y muestra su última ubicación.
 */
class GpsLocationManager(
    private val context: Context,
    private val onLocationUpdated: (Location?) -> Unit,
    private val onDisconnectReport: (DisconnectReport) -> Unit
) {

    companion object {
        private const val PREFS = "dronau_gps_prefs"
        private const val KEY_LAST_LAT = "last_lost_lat"
        private const val KEY_LAST_LON = "last_lost_lon"
        private const val KEY_LAST_ACC = "last_lost_acc"
        private const val KEY_LAST_TIME = "last_lost_time"
        private const val KEY_LAST_REASON = "last_lost_reason"
        private const val CHANNEL_ID = "dron_gps_lost"
        private const val NOTIF_ID = 7001
    }

    private val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Volatile
    var lastLocation: Location? = null
        private set

    private var tracking = false

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            if (isBetterLocation(location, lastLocation)) {
                lastLocation = location
                onLocationUpdated(location)
            }
        }

        @Deprecated("Deprecated in Android API 29")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {
            onLocationUpdated(lastLocation)
        }
        override fun onProviderDisabled(provider: String) {
            onLocationUpdated(if (isGpsEnabled()) lastLocation else null)
        }
    }

    init {
        ensureNotificationChannel()
    }

    fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun isGpsEnabled(): Boolean =
        try {
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        } catch (_: Exception) {
            false
        }

    fun getSavedLastLostReport(): DisconnectReport? {
        if (!prefs.contains(KEY_LAST_LAT) || !prefs.contains(KEY_LAST_LON)) return null
        val lat = java.lang.Double.longBitsToDouble(prefs.getLong(KEY_LAST_LAT, 0L))
        val lon = java.lang.Double.longBitsToDouble(prefs.getLong(KEY_LAST_LON, 0L))
        val acc = prefs.getFloat(KEY_LAST_ACC, -1f).takeIf { it >= 0f }
        val time = prefs.getString(KEY_LAST_TIME, "") ?: ""
        val reason = prefs.getString(KEY_LAST_REASON, "Última desconexión registrada") ?: ""
        return DisconnectReport(
            reason = reason,
            latitude = lat,
            longitude = lon,
            accuracyMeters = acc,
            timestampText = time,
            battery = null,
            heightCm = null
        )
    }

    @SuppressLint("MissingPermission")
    fun startTracking() {
        if (!hasLocationPermission()) {
            onLocationUpdated(null)
            return
        }
        seedLastKnown()
        if (tracking) return
        tracking = true
        val providers = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER
        )
        for (p in providers) {
            try {
                if (lm.allProviders.contains(p)) {
                    lm.requestLocationUpdates(p, 2000L, 1f, listener)
                }
            } catch (_: Exception) {}
        }
        onLocationUpdated(lastLocation)
    }

    fun stopTracking() {
        if (!tracking) return
        tracking = false
        try {
            lm.removeUpdates(listener)
        } catch (_: Exception) {}
    }

    @SuppressLint("MissingPermission")
    private fun seedLastKnown() {
        if (!hasLocationPermission()) return
        val providers = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        )
        for (p in providers) {
            try {
                val loc = lm.getLastKnownLocation(p)
                if (loc != null && isBetterLocation(loc, lastLocation)) {
                    lastLocation = loc
                }
            } catch (_: Exception) {}
        }
    }

    /**
     * Se invoca al finalizar o cortarse la conexión con el dron.
     * Guarda la última ubicación GPS, muestra una notificación con enlace al mapa
     * y abre la alerta en pantalla con las coordenadas exactas.
     */
    fun onDroneDisconnected(reason: String, battery: Int? = null, heightCm: Int? = null) {
        if (lastLocation == null) seedLastKnown()
        val loc = lastLocation
        val nowStr = SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.getDefault()).format(Date())

        if (loc != null) {
            prefs.edit()
                .putLong(KEY_LAST_LAT, java.lang.Double.doubleToRawLongBits(loc.latitude))
                .putLong(KEY_LAST_LON, java.lang.Double.doubleToRawLongBits(loc.longitude))
                .putFloat(KEY_LAST_ACC, if (loc.hasAccuracy()) loc.accuracy else -1f)
                .putString(KEY_LAST_TIME, nowStr)
                .putString(KEY_LAST_REASON, reason)
                .apply()
        }

        val report = DisconnectReport(
            reason = reason,
            latitude = loc?.latitude,
            longitude = loc?.longitude,
            accuracyMeters = loc?.takeIf { it.hasAccuracy() }?.accuracy,
            timestampText = nowStr,
            battery = battery,
            heightCm = heightCm
        )

        postNotification(report)
        onDisconnectReport(report)
    }

    private fun ensureNotificationChannel() {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Ubicación GPS del dron",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Muestra las últimas coordenadas GPS al desconectarse del dron."
            enableVibration(true)
        }
        nm.createNotificationChannel(ch)
    }

    @SuppressLint("MissingPermission")
    private fun postNotification(report: DisconnectReport) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                return
            }
        }
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val mapIntent = buildOpenMapIntent(report)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val pending = mapIntent?.let { PendingIntent.getActivity(context, 0, it, flags) }

            val shortText = if (report.latitude != null && report.longitude != null) {
                "Última ubicación: ${report.coordsText()} (tocá para abrir mapa)"
            } else {
                "Desconexión registrada sin señal GPS activa."
            }

            val builder = Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_gps)
                .setContentTitle("Última ubicación del dron")
                .setContentText(shortText)
                .setStyle(Notification.BigTextStyle().bigText(report.shareMessage()))
                .setAutoCancel(true)
            if (pending != null) builder.setContentIntent(pending)

            nm.notify(NOTIF_ID, builder.build())
        } catch (_: Exception) {}
    }

    fun buildOpenMapIntent(report: DisconnectReport): Intent? {
        val lat = report.latitude ?: return null
        val lon = report.longitude ?: return null
        val uri = Uri.parse(
            String.format(Locale.US, "geo:%.6f,%.6f?q=%.6f,%.6f(Dron+Tello)", lat, lon, lat, lon)
        )
        return Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun openInMaps(report: DisconnectReport) {
        val geo = buildOpenMapIntent(report)
        if (geo != null) {
            try {
                context.startActivity(geo)
                return
            } catch (_: Exception) {}
        }
        val url = report.mapsUrl() ?: return
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {}
    }

    fun shareCoordinates(report: DisconnectReport) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Última ubicación del dron - DronAU")
            putExtra(Intent.EXTRA_TEXT, report.shareMessage())
        }
        try {
            context.startActivity(
                Intent.createChooser(send, "Compartir ubicación del dron")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {}
    }

    private fun isBetterLocation(candidate: Location, current: Location?): Boolean {
        if (current == null) return true
        val timeDelta = candidate.time - current.time
        if (timeDelta > 60_000L) return true
        if (timeDelta < -60_000L) return false
        val isNewer = timeDelta > 0
        val accDelta = (candidate.accuracy - current.accuracy).toInt()
        if (accDelta < 0) return true
        if (isNewer && accDelta <= 0) return true
        if (isNewer && accDelta <= 30 && candidate.provider == LocationManager.GPS_PROVIDER) return true
        return false
    }
}
