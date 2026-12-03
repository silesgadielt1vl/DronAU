package com.dron.app

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

/**
 * Pantalla de bloqueo obligatoria con huella digital del dispositivo.
 * - No permite acceder a la app hasta validar la huella.
 * - No impone límite de intentos fallidos: siempre permite reintentar
 *   (y si el sensor de Android entra en pausa temporal de 30s por seguridad del hardware,
 *   muestra una cuenta regresiva y relanza el escáner automáticamente).
 */
class BiometricGate(
    private val activity: FragmentActivity,
    private val onUnlocked: () -> Unit
) {

    private val ui = Handler(Looper.getMainLooper())
    private val authenticators =
        BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.BIOMETRIC_WEAK

    var isUnlocked: Boolean = false
        private set

    private var promptActive = false
    private var retryCountdown = 0
    private var lockoutRunnable: Runnable? = null

    private lateinit var overlayView: FrameLayout
    private lateinit var tvStatus: TextView
    private lateinit var btnScan: Button
    private lateinit var btnSettings: Button
    private lateinit var iconCircle: FrameLayout

    private val biometricPrompt: BiometricPrompt = BiometricPrompt(
        activity,
        ContextCompat.getMainExecutor(activity),
        object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                promptActive = false
                cancelLockoutTimer()
                isUnlocked = true
                overlayView.visibility = View.GONE
                onUnlocked()
            }

            override fun onAuthenticationFailed() {
                // Sin límite de fallas en la app: avisamos y seguimos esperando intentos.
                setLockStatus("Huella no reconocida. Intentá nuevamente (sin límite de intentos).", "#FFB74D")
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                promptActive = false
                if (isUnlocked) return
                when (errorCode) {
                    BiometricPrompt.ERROR_LOCKOUT -> {
                        // El hardware de Android aplica una pausa de 30s tras 5 fallos seguidos del sensor.
                        // No bloqueamos al usuario: hacemos cuenta regresiva y reabrimos automáticamente.
                        startLockoutAutoRetry(30)
                    }
                    BiometricPrompt.ERROR_LOCKOUT_PERMANENT -> {
                        setLockStatus(
                            "El sistema pausó el sensor de huella. Desbloqueá el celular una vez con tu clave y tocá \"ESCANEAR HUELLA\".",
                            "#EF5350"
                        )
                    }
                    BiometricPrompt.ERROR_USER_CANCELED,
                    BiometricPrompt.ERROR_NEGATIVE_BUTTON,
                    BiometricPrompt.ERROR_CANCELED,
                    BiometricPrompt.ERROR_TIMEOUT -> {
                        setLockStatus(
                            "Se requiere huella digital para ingresar. Tocá el botón para escanear.",
                            "#C9C4C2"
                        )
                    }
                    BiometricPrompt.ERROR_NO_BIOMETRICS -> {
                        showEnrollRequired()
                    }
                    else -> {
                        setLockStatus("Error del sensor: $errString. Tocá para reintentar.", "#FFB74D")
                    }
                }
            }
        }
    )

    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radius: Int, stroke: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = dp(radius).toFloat()
            setColor(color)
            if (stroke != 0) setStroke(dp(2), stroke)
        }

    fun buildOverlayView(): View {
        val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

        overlayView = FrameLayout(activity).apply {
            setBackgroundColor(Color.parseColor("#1E1A19"))
            isClickable = true
            isFocusable = true
            elevation = dp(24).toFloat()
            layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
        }

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = rounded(Color.parseColor("#272221"), 28, Color.parseColor("#3A3433"))
            setPadding(dp(32), dp(24), dp(32), dp(24))
            layoutParams = FrameLayout.LayoutParams(dp(440), WRAP).apply {
                gravity = Gravity.CENTER
            }
        }

        // Encabezado con logo
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(ImageView(activity).apply {
            setImageResource(R.drawable.logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }, LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(12) })
        header.addView(TextView(activity).apply {
            text = "DronAU  •  Acceso Seguro"
            textSize = 20f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        })
        card.addView(header)

        // Círculo con ícono de huella tocable
        iconCircle = FrameLayout(activity).apply {
            background = rounded(Color.parseColor("#332D2C"), 48, Color.parseColor("#3F8B4C"))
            layoutParams = LinearLayout.LayoutParams(dp(92), dp(92)).apply {
                topMargin = dp(18)
                bottomMargin = dp(14)
            }
            setOnClickListener { promptFingerprint() }
        }
        iconCircle.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_fingerprint)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }, FrameLayout.LayoutParams(dp(56), dp(56)).apply { gravity = Gravity.CENTER })
        card.addView(iconCircle)

        tvStatus = TextView(activity).apply {
            text = "Colocá tu huella digital para ingresar a la aplicación."
            textSize = 14f
            setTextColor(Color.parseColor("#C9C4C2"))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply {
                bottomMargin = dp(16)
            }
        }
        card.addView(tvStatus)

        btnScan = Button(activity).apply {
            text = "ESCANEAR HUELLA"
            setTextColor(Color.WHITE)
            isAllCaps = true
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            stateListAnimator = null
            background = rounded(Color.parseColor("#3F8B4C"), 26)
            layoutParams = LinearLayout.LayoutParams(MATCH, dp(48))
            setOnClickListener { promptFingerprint() }
        }
        card.addView(btnScan)

        btnSettings = Button(activity).apply {
            text = "CONFIGURAR HUELLA EN EL CELULAR"
            setTextColor(Color.WHITE)
            isAllCaps = true
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            stateListAnimator = null
            background = rounded(Color.parseColor("#0277BD"), 24)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(MATCH, dp(44)).apply { topMargin = dp(10) }
            setOnClickListener { openBiometricSettings() }
        }
        card.addView(btnSettings)

        overlayView.addView(card)
        return overlayView
    }

    fun promptFingerprint() {
        if (isUnlocked || promptActive) return
        val bm = BiometricManager.from(activity)
        when (bm.canAuthenticate(authenticators)) {
            BiometricManager.BIOMETRIC_SUCCESS -> {
                btnSettings.visibility = View.GONE
                cancelLockoutTimer()
                setLockStatus("Escaneando huella digital…", "#C9C4C2")
                val info = BiometricPrompt.PromptInfo.Builder()
                    .setTitle("Ingreso a DronAU")
                    .setSubtitle("Verificá tu huella digital para controlar el dron")
                    .setNegativeButtonText("Cerrar diálogo")
                    .setAllowedAuthenticators(authenticators)
                    .setConfirmationRequired(false)
                    .build()
                promptActive = true
                try {
                    biometricPrompt.authenticate(info)
                } catch (e: Exception) {
                    promptActive = false
                    setLockStatus("No se pudo abrir el sensor: ${e.message}. Tocá para reintentar.", "#FFB74D")
                }
            }
            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> {
                showEnrollRequired()
            }
            BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE -> {
                btnSettings.visibility = View.GONE
                setLockStatus(
                    "Este dispositivo no tiene sensor de huella digital disponible.",
                    "#EF5350"
                )
            }
            BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE -> {
                btnSettings.visibility = View.GONE
                setLockStatus(
                    "Sensor de huella temporalmente no disponible. Reintentá en unos segundos.",
                    "#FFB74D"
                )
            }
            else -> {
                setLockStatus("Sensor biométrico no listo. Tocá \"ESCANEAR HUELLA\" para reintentar.", "#FFB74D")
            }
        }
    }

    private fun showEnrollRequired() {
        btnSettings.visibility = View.VISIBLE
        setLockStatus(
            "No hay huellas digitales registradas en este celular. Registrá una en Ajustes y luego tocá \"ESCANEAR HUELLA\".",
            "#FFB74D"
        )
    }

    private fun openBiometricSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(Settings.ACTION_BIOMETRIC_ENROLL).apply {
                putExtra(Settings.EXTRA_BIOMETRIC_AUTHENTICATORS_ALLOWED, authenticators)
            }
        } else {
            Intent(Settings.ACTION_SECURITY_SETTINGS)
        }
        try {
            activity.startActivity(intent)
        } catch (_: Exception) {
            try {
                activity.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
            } catch (_: Exception) {}
        }
    }

    private fun startLockoutAutoRetry(seconds: Int) {
        cancelLockoutTimer()
        retryCountdown = seconds
        val r = object : Runnable {
            override fun run() {
                if (isUnlocked) return
                if (retryCountdown > 0) {
                    setLockStatus(
                        "Pausa del sensor del celular (${retryCountdown}s). Reintentando automáticamente…",
                        "#FFB74D"
                    )
                    retryCountdown--
                    ui.postDelayed(this, 1000L)
                } else {
                    promptFingerprint()
                }
            }
        }
        lockoutRunnable = r
        ui.post(r)
    }

    private fun cancelLockoutTimer() {
        lockoutRunnable?.let { ui.removeCallbacks(it) }
        lockoutRunnable = null
    }

    private fun setLockStatus(msg: String, colorHex: String) {
        ui.post {
            tvStatus.text = msg
            tvStatus.setTextColor(Color.parseColor(colorHex))
        }
    }

    fun destroy() {
        cancelLockoutTimer()
        if (promptActive) {
            try { biometricPrompt.cancelAuthentication() } catch (_: Exception) {}
            promptActive = false
        }
    }
}
