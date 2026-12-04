package com.dron.app

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

/**
 * Pantalla de bloqueo obligatoria:
 * - En celulares con huella digital registrada: exige huella (sin límite de fallas, con reintento automático tras pausa de 30s).
 * - En celulares sin sensor de huella (o sin huella registrada): exige código/PIN
 *   (PIN/clave del sistema si existe, o un código numérico propio de la app), también sin límite de fallas.
 */
class BiometricGate(
    private val activity: FragmentActivity,
    private val onUnlocked: () -> Unit
) {

    companion object {
        const val REQ_DEVICE_CREDENTIAL = 301
        private const val LOCK_PREFS = "dronau_lock_prefs"
        private const val KEY_APP_PIN = "app_access_pin"
    }

    private val ui = Handler(Looper.getMainLooper())
    private val bioAuthenticators =
        BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.BIOMETRIC_WEAK
    private val prefs = activity.getSharedPreferences(LOCK_PREFS, Context.MODE_PRIVATE)

    var isUnlocked: Boolean = false
        private set

    private var promptActive = false
    private var retryCountdown = 0
    private var lockoutRunnable: Runnable? = null

    private lateinit var overlayView: FrameLayout
    private lateinit var tvStatus: TextView
    private lateinit var btnScan: Button
    private lateinit var pinBox: LinearLayout
    private lateinit var etPin: EditText
    private lateinit var btnPinSubmit: Button
    private lateinit var iconCircle: FrameLayout

    private val biometricPrompt: BiometricPrompt = BiometricPrompt(
        activity,
        ContextCompat.getMainExecutor(activity),
        object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                unlockNow()
            }

            override fun onAuthenticationFailed() {
                setLockStatus("Verificación fallida. Intentá nuevamente (sin límite de intentos).", "#FFB74D")
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                promptActive = false
                if (isUnlocked) return
                when (errorCode) {
                    BiometricPrompt.ERROR_LOCKOUT -> startLockoutAutoRetry(30)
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
                        setLockStatus("Se requiere autenticación para ingresar. Tocá el botón para reintentar.", "#C9C4C2")
                    }
                    BiometricPrompt.ERROR_NO_BIOMETRICS,
                    BiometricPrompt.ERROR_HW_NOT_PRESENT,
                    BiometricPrompt.ERROR_HW_UNAVAILABLE -> {
                        enterCodeFallbackMode(autoLaunchDevicePin = false)
                    }
                    else -> {
                        setLockStatus("Error del sensor: $errString. Tocá para reintentar.", "#FFB74D")
                    }
                }
            }
        }
    )

    private fun unlockNow() {
        promptActive = false
        cancelLockoutTimer()
        isUnlocked = true
        overlayView.visibility = View.GONE
        onUnlocked()
    }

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
            setPadding(dp(28), dp(20), dp(28), dp(20))
            layoutParams = FrameLayout.LayoutParams(dp(440), WRAP).apply {
                gravity = Gravity.CENTER
            }
        }

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(ImageView(activity).apply {
            setImageResource(R.drawable.logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }, LinearLayout.LayoutParams(dp(38), dp(38)).apply { rightMargin = dp(12) })
        header.addView(TextView(activity).apply {
            text = "DronAU  •  Acceso Seguro"
            textSize = 20f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        })
        card.addView(header)

        iconCircle = FrameLayout(activity).apply {
            background = rounded(Color.parseColor("#332D2C"), 44, Color.parseColor("#3F8B4C"))
            layoutParams = LinearLayout.LayoutParams(dp(80), dp(80)).apply {
                topMargin = dp(14)
                bottomMargin = dp(12)
            }
            setOnClickListener { promptAuth() }
        }
        iconCircle.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_fingerprint)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }, FrameLayout.LayoutParams(dp(48), dp(48)).apply { gravity = Gravity.CENTER })
        card.addView(iconCircle)

        tvStatus = TextView(activity).apply {
            text = "Colocá tu huella digital para ingresar a la aplicación."
            textSize = 13.5f
            setTextColor(Color.parseColor("#C9C4C2"))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply {
                bottomMargin = dp(12)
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
            background = rounded(Color.parseColor("#3F8B4C"), 24)
            layoutParams = LinearLayout.LayoutParams(MATCH, dp(46))
            setOnClickListener { promptAuth() }
        }
        card.addView(btnScan)

        // Contenedor de código numérico para teléfonos sin huella digital (ni clave de sistema)
        pinBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) }
        }
        etPin = EditText(activity).apply {
            hint = "Ingresá el código (4 dígitos o más)"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#9E9896"))
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            gravity = Gravity.CENTER
            textSize = 16f
            background = rounded(Color.parseColor("#332D2C"), 16, Color.parseColor("#554D4B"))
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP)
        }
        pinBox.addView(etPin)

        btnPinSubmit = Button(activity).apply {
            text = "INGRESAR CON CÓDIGO"
            setTextColor(Color.WHITE)
            isAllCaps = true
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            stateListAnimator = null
            background = rounded(Color.parseColor("#3F8B4C"), 24)
            layoutParams = LinearLayout.LayoutParams(MATCH, dp(46)).apply { topMargin = dp(10) }
            setOnClickListener { onPinSubmit() }
        }
        pinBox.addView(btnPinSubmit)
        card.addView(pinBox)

        overlayView.addView(card)
        return overlayView
    }

    /** Inicia la verificación: huella si está disponible, o código/PIN si el celular no tiene huella. */
    fun promptFingerprint() = promptAuth()

    private fun promptAuth() {
        if (isUnlocked || promptActive) return
        val bm = BiometricManager.from(activity)
        when (bm.canAuthenticate(bioAuthenticators)) {
            BiometricManager.BIOMETRIC_SUCCESS -> {
                pinBox.visibility = View.GONE
                btnScan.visibility = View.VISIBLE
                btnScan.text = "ESCANEAR HUELLA"
                cancelLockoutTimer()
                setLockStatus("Escaneando huella digital…", "#C9C4C2")
                val info = BiometricPrompt.PromptInfo.Builder()
                    .setTitle("Ingreso a DronAU")
                    .setSubtitle("Verificá tu huella digital para controlar el dron")
                    .setNegativeButtonText("Cerrar diálogo")
                    .setAllowedAuthenticators(bioAuthenticators)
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
            else -> {
                // Celular sin sensor de huella o sin huella registrada -> acceso con código / PIN
                enterCodeFallbackMode(autoLaunchDevicePin = true)
            }
        }
    }

    private fun enterCodeFallbackMode(autoLaunchDevicePin: Boolean) {
        val km = activity.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val hasDevicePin = km?.isDeviceSecure == true

        if (hasDevicePin) {
            pinBox.visibility = View.GONE
            btnScan.visibility = View.VISIBLE
            btnScan.text = "INGRESAR CON CÓDIGO / PIN"
            setLockStatus(
                "Este celular no tiene huella activa. Ingresá el código o PIN del celular (sin límite de intentos).",
                "#C9C4C2"
            )
            if (autoLaunchDevicePin) {
                launchDeviceCredentialPrompt()
            }
        } else {
            // El celular tampoco tiene bloqueo de pantalla: usamos un código numérico propio de la app
            btnScan.visibility = View.GONE
            pinBox.visibility = View.VISIBLE
            val savedPin = prefs.getString(KEY_APP_PIN, null)
            if (savedPin.isNullOrEmpty()) {
                btnPinSubmit.text = "CREAR CÓDIGO Y ENTRAR"
                setLockStatus(
                    "Este celular no tiene huella ni clave. Creá un código numérico (mín. 4 dígitos) para proteger la app.",
                    "#81D4FA"
                )
            } else {
                btnPinSubmit.text = "INGRESAR CON CÓDIGO"
                setLockStatus(
                    "Ingresá tu código de acceso para entrar (sin límite de intentos).",
                    "#C9C4C2"
                )
            }
        }
    }

    private fun launchDeviceCredentialPrompt() {
        if (isUnlocked || promptActive) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val info = BiometricPrompt.PromptInfo.Builder()
                .setTitle("Ingreso a DronAU")
                .setSubtitle("Ingresá el código / PIN del celular")
                .setAllowedAuthenticators(BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                .build()
            promptActive = true
            try {
                biometricPrompt.authenticate(info)
            } catch (_: Exception) {
                promptActive = false
                launchLegacyKeyguardPin()
            }
        } else {
            launchLegacyKeyguardPin()
        }
    }

    private fun launchLegacyKeyguardPin() {
        val km = activity.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return
        @Suppress("DEPRECATION")
        val intent = km.createConfirmDeviceCredentialIntent(
            "Ingreso a DronAU",
            "Ingresá el código / PIN del celular"
        )
        if (intent != null) {
            promptActive = true
            try {
                @Suppress("DEPRECATION")
                activity.startActivityForResult(intent, REQ_DEVICE_CREDENTIAL)
            } catch (_: Exception) {
                promptActive = false
                showInAppPinDirectly()
            }
        } else {
            showInAppPinDirectly()
        }
    }

    private fun showInAppPinDirectly() {
        btnScan.visibility = View.GONE
        pinBox.visibility = View.VISIBLE
        val savedPin = prefs.getString(KEY_APP_PIN, null)
        btnPinSubmit.text = if (savedPin.isNullOrEmpty()) "CREAR CÓDIGO Y ENTRAR" else "INGRESAR CON CÓDIGO"
        setLockStatus("Ingresá tu código numérico para entrar.", "#C9C4C2")
    }

    fun handleActivityResult(requestCode: Int, resultCode: Int): Boolean {
        if (requestCode != REQ_DEVICE_CREDENTIAL) return false
        promptActive = false
        if (resultCode == Activity.RESULT_OK) {
            unlockNow()
        } else {
            setLockStatus("Código cancelado o incorrecto. Tocá el botón para reintentar.", "#FFB74D")
        }
        return true
    }

    private fun onPinSubmit() {
        val entered = etPin.text.toString().trim()
        val savedPin = prefs.getString(KEY_APP_PIN, null)
        if (savedPin.isNullOrEmpty()) {
            if (entered.length < 4) {
                setLockStatus("El código debe tener al menos 4 números.", "#FFB74D")
                return
            }
            prefs.edit().putString(KEY_APP_PIN, entered).apply()
            etPin.setText("")
            unlockNow()
        } else {
            if (entered == savedPin) {
                etPin.setText("")
                unlockNow()
            } else {
                etPin.setText("")
                setLockStatus("Código incorrecto. Intentá nuevamente (sin límite de intentos).", "#EF5350")
            }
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
                    promptAuth()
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
            if (::tvStatus.isInitialized) {
                tvStatus.text = msg
                tvStatus.setTextColor(Color.parseColor(colorHex))
            }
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
