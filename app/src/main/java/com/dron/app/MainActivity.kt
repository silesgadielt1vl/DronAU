package com.dron.app

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.location.Location
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognizerIntent
import android.text.InputType
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import java.util.Locale

class MainActivity : FragmentActivity() {

    companion object {
        private const val REQ_AUDIO = 101
        private const val REQ_GPS_NOTIF = 102
        private const val REQ_SMS = 103
        private const val REQ_SPEECH_FALLBACK = 201
    }

    private val ui = Handler(Looper.getMainLooper())
    private val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

    private lateinit var tv: TextureView
    private lateinit var overlay: OverlayView
    private lateinit var placeholder: TextView
    private lateinit var rightPanel: View
    private lateinit var topVideoActions: LinearLayout
    private lateinit var btnFull: Button
    private lateinit var btnLandQuick: Button
    private lateinit var tvBatteryHud: TextView
    private lateinit var btnMic: ImageButton
    private lateinit var btnMicFull: ImageButton
    private lateinit var confirmFollowBanner: LinearLayout
    private lateinit var tvEstado: TextView
    private lateinit var tvBateria: TextView
    private lateinit var tvPersona: TextView
    private lateinit var tvVoz: TextView
    private lateinit var tvGps: TextView
    private lateinit var btnConn: Button
    private lateinit var btnVideo: Button
    private lateinit var btnTakeoff: Button
    private lateinit var btnLand: Button
    private lateinit var btnFollow: Button

    private lateinit var cm: ConnectivityManager
    private var netCb: ConnectivityManager.NetworkCallback? = null
    private var client: TelloClient? = null
    @Volatile private var decoder: H264VideoDecoder? = null
    private var videoStartMs = 0L
    private var retried = false
    private val tracker = PersonTracker()
    private val follow = AutoFollowController()

    private lateinit var biometricGate: BiometricGate
    private lateinit var voiceManager: VoiceCommandManager
    private lateinit var gpsManager: GpsLocationManager

    @Volatile private var connected = false
    @Volatile private var takingOff = false
    private var analyzing = false
    private var following = false
    private var detecting = false
    private var fullscreen = false
    private var firstFrame = false
    private var surfaceTex: SurfaceTexture? = null
    private var pendingVoiceStart = false
    private var pendingSmsPhone: String? = null
    private var lowBatWarned20 = false
    private var lowBatWarned10 = false

    // Confirmación de seguimiento al detectar persona
    private var followPromptVisible = false
    private var followPromptDismissed = false
    private var consecutivePersonFrames = 0
    private var lastPersonSeenMs = 0L

    // Bitmap reutilizable liviano (240x180) para no frenar el video en la GPU
    private val BMP_W = 240
    private val BMP_H = 180
    private var analysisBitmap: Bitmap? = null

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_FULLSCREEN
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager

        gpsManager = GpsLocationManager(
            context = this,
            onLocationUpdated = { loc -> updateGpsLabel(loc) },
            onDisconnectReport = { report -> ui.post { showDisconnectAlertDialog(report) } },
            onSmsStatus = { msg ->
                ui.post {
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    setStatus(msg)
                }
            }
        )

        voiceManager = VoiceCommandManager(
            context = this,
            onListeningChanged = { listening -> ui.post { updateMicButtons(listening) } },
            onFeedback = { msg -> ui.post { tvVoz.text = "Voz: $msg" } },
            onCommand = { action, spoken -> ui.post { executeVoiceAction(action, spoken) } },
            onFallbackIntent = { intent ->
                try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(intent, REQ_SPEECH_FALLBACK)
                } catch (_: Exception) {
                    ui.post { tvVoz.text = "Voz: reconocimiento no disponible en este dispositivo" }
                }
            }
        )

        biometricGate = BiometricGate(this) {
            onAppUnlocked()
        }

        buildUi()
        applyImmersiveFullscreen()

        // Lanza la verificación de huella apenas inicia la pantalla
        ui.post { biometricGate.promptFingerprint() }
    }

    private fun onAppUnlocked() {
        applyImmersiveFullscreen()
        requestGpsAndNotificationPermissions()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!biometricGate.isUnlocked) {
            moveTaskToBack(true)
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveFullscreen()
    }

    /** Oculta barra de estado y barra de navegación para cámara 100% pantalla completa sin bordes. */
    private fun applyImmersiveFullscreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let { ctrl ->
                ctrl.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                ctrl.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_FULLSCREEN
        }
    }

    // ---------------------------------------------------------------- UI

    private fun rounded(color: Int, radius: Int, stroke: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = dp(radius).toFloat()
            setColor(color)
            if (stroke != 0) setStroke(dp(2), stroke)
        }

    private fun makeBtn(text: String, bg: Int, stroke: Int = 0): Button = Button(this).apply {
        this.text = text
        setTextColor(Color.WHITE)
        isAllCaps = true
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        stateListAnimator = null
        background = rounded(bg, 26, stroke)
        layoutParams = LinearLayout.LayoutParams(MATCH, dp(48)).apply { topMargin = dp(8) }
    }

    private fun makeMicButton(sizeDp: Int): ImageButton = ImageButton(this).apply {
        setImageResource(R.drawable.ic_mic)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        val pad = dp(sizeDp / 4)
        setPadding(pad, pad, pad, pad)
        contentDescription = "Comando por voz"
        // Inactivo = rojo; activo (escuchando) = verde
        background = rounded(Color.parseColor("#D32F2F"), sizeDp / 2)
        setOnClickListener { onMicPressed() }
    }

    private fun makeText(t: String, size: Float, color: Int): TextView = TextView(this).apply {
        text = t
        textSize = size
        setTextColor(color)
    }

    private fun buildUi() {
        // Contenedor raíz 100% pantalla completa, fondo negro y 0 bordes alrededor de la cámara
        val outerRoot = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        // ---- Cámara a pantalla completa real (sin márgenes ni marcos)
        tv = TextureView(this)
        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { surfaceTex = st }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { surfaceTex = null; return true }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
        outerRoot.addView(tv, FrameLayout.LayoutParams(MATCH, MATCH))

        placeholder = TextView(this).apply {
            text = "DJI TELLO\n\nConectate al dron y luego iniciá el análisis de video."
            setTextColor(Color.parseColor("#C9C4C2"))
            textSize = 18f
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            setPadding(dp(32), dp(32), dp(32), dp(32))
        }
        outerRoot.addView(placeholder, FrameLayout.LayoutParams(MATCH, MATCH))

        overlay = OverlayView(this)
        outerRoot.addView(overlay, FrameLayout.LayoutParams(MATCH, MATCH))

        // ---- Barra flotante de confirmación cuando se detecta una persona
        confirmFollowBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(Color.parseColor("#E61E1A19"), 24, Color.parseColor("#4CAF50"))
            setPadding(dp(16), dp(10), dp(12), dp(10))
            visibility = View.GONE
        }
        confirmFollowBanner.addView(makeText("Persona detectada — ¿Seguir automáticamente?", 14f, Color.WHITE).apply {
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(WRAP, WRAP).apply { rightMargin = dp(12) }
        })
        val btnConfirmYes = Button(this).apply {
            text = "SÍ, SEGUIR"
            setTextColor(Color.WHITE)
            isAllCaps = true
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            stateListAnimator = null
            background = rounded(Color.parseColor("#3F8B4C"), 20)
            setPadding(dp(14), 0, dp(14), 0)
            setOnClickListener { confirmAutoFollow(true) }
        }
        val btnConfirmNo = Button(this).apply {
            text = "NO"
            setTextColor(Color.WHITE)
            isAllCaps = true
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            stateListAnimator = null
            background = rounded(Color.parseColor("#554D4B"), 20)
            setPadding(dp(14), 0, dp(14), 0)
            setOnClickListener { confirmAutoFollow(false) }
        }
        confirmFollowBanner.addView(btnConfirmYes, LinearLayout.LayoutParams(WRAP, dp(38)).apply { rightMargin = dp(8) })
        confirmFollowBanner.addView(btnConfirmNo, LinearLayout.LayoutParams(WRAP, dp(38)))
        outerRoot.addView(confirmFollowBanner, FrameLayout.LayoutParams(WRAP, WRAP).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(18)
        })

        // ---- Barra flotante superior (Mic + Aterrizar rápido + Botón Pantalla completa / Controles)
        topVideoActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        btnMicFull = makeMicButton(42).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply { rightMargin = dp(8) }
        }
        topVideoActions.addView(btnMicFull)

        btnLandQuick = Button(this).apply {
            text = "ATERRIZAR"
            setTextColor(Color.WHITE)
            isAllCaps = true
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            stateListAnimator = null
            background = rounded(Color.parseColor("#B71C1C"), 22)
            setPadding(dp(14), 0, dp(14), 0)
            visibility = View.GONE
            setOnClickListener { onLand() }
        }
        topVideoActions.addView(btnLandQuick, LinearLayout.LayoutParams(WRAP, dp(42)).apply { rightMargin = dp(8) })

        btnFull = Button(this).apply {
            text = "⛶  Pantalla completa"
            setTextColor(Color.WHITE)
            isAllCaps = false
            textSize = 13f
            stateListAnimator = null
            background = rounded(Color.parseColor("#CC0277BD"), 22)
            setPadding(dp(14), 0, dp(14), 0)
            setOnClickListener { toggleFullscreen() }
        }
        topVideoActions.addView(btnFull, LinearLayout.LayoutParams(WRAP, dp(42)).apply { rightMargin = dp(8) })

        // Indicador de batería siempre visible en pantalla (incluso en pantalla completa)
        tvBatteryHud = TextView(this).apply {
            text = "BAT --%"
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = rounded(Color.parseColor("#CC263238"), 20, Color.parseColor("#4CAF50"))
            setPadding(dp(12), dp(6), dp(12), dp(6))
            visibility = View.GONE
        }
        topVideoActions.addView(tvBatteryHud, LinearLayout.LayoutParams(WRAP, dp(42)))

        outerRoot.addView(topVideoActions, FrameLayout.LayoutParams(WRAP, WRAP).apply {
            gravity = Gravity.TOP or Gravity.START
            topMargin = dp(12)
            leftMargin = dp(12)
        })

        // ---- Panel de control superpuesto a la derecha (semitransparente, se oculta por completo en pantalla completa)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#DD1E1A19"))
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(ImageView(this).apply {
            setImageResource(R.drawable.logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }, LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(10) })
        header.addView(makeText("Dron V5", 24f, Color.WHITE).apply {
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, WRAP, 1f)
        })
        btnMic = makeMicButton(44).apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        }
        header.addView(btnMic)
        panel.addView(header)

        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.parseColor("#332D2C"), 14)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) }
        }
        tvEstado = makeText("Estado: desconectado", 14f, Color.WHITE)
        tvBateria = makeText("Batería: --", 12.5f, Color.parseColor("#A5D6A7"))
        tvPersona = makeText("Persona: sin análisis", 12f, Color.parseColor("#A9A3A1"))
        tvVoz = makeText("Voz: tocá el micrófono para dar un comando", 11.5f, Color.parseColor("#81D4FA"))
        tvGps = makeText("GPS: esperando permisos…", 11.5f, Color.parseColor("#A5D6A7"))
        statusCard.addView(tvEstado)
        statusCard.addView(tvBateria)
        statusCard.addView(tvPersona)
        statusCard.addView(tvVoz)
        statusCard.addView(tvGps)

        val gpsActionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(6) }
        }
        val btnGpsConfig = Button(this).apply {
            text = "Ubicación GPS / Número SMS"
            setTextColor(Color.WHITE)
            isAllCaps = false
            textSize = 11f
            stateListAnimator = null
            background = rounded(Color.parseColor("#453E3C"), 14)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            layoutParams = LinearLayout.LayoutParams(MATCH, dp(32))
            setOnClickListener { showGpsConfigDialog() }
        }
        gpsActionRow.addView(btnGpsConfig)
        statusCard.addView(gpsActionRow)
        panel.addView(statusCard)

        btnConn = makeBtn("CONECTAR AL TELLO", Color.parseColor("#C62828"))
        btnVideo = makeBtn("INICIAR ANÁLISIS DE VIDEO", Color.parseColor("#0277BD"))
        btnTakeoff = makeBtn("DESPEGAR", Color.parseColor("#3F8B4C"))
        btnLand = makeBtn("ATERRIZAR", Color.parseColor("#8A7B33"))
        btnFollow = makeBtn("SEGUIMIENTO AUTOMÁTICO: OFF", Color.parseColor("#201C1B"), Color.parseColor("#8A7B33"))
        panel.addView(btnConn)
        panel.addView(btnVideo)
        panel.addView(btnTakeoff)
        panel.addView(btnLand)
        panel.addView(btnFollow)

        panel.addView(makeText(
            "Seguimiento activo: al confirmar, el dron gira, se desplaza lateralmente, ajusta altura y avanza o retrocede siguiendo a la persona.",
            11.5f, Color.parseColor("#B5AEAC")
        ).apply { setPadding(dp(4), dp(10), dp(4), 0) })
        panel.addView(makeText(
            "Comandos de voz: tocá el micrófono y decí \"conectar\", \"iniciar video\", \"despegar\", \"aterrizar\", \"seguimiento\" o \"pantalla completa\".",
            11.5f, Color.parseColor("#B5AEAC")
        ).apply { setPadding(dp(4), dp(6), dp(4), 0) })

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(panel, ViewGroup.LayoutParams(MATCH, WRAP))
        }
        rightPanel = scroll
        outerRoot.addView(scroll, FrameLayout.LayoutParams(dp(300), MATCH).apply {
            gravity = Gravity.END
        })

        // Pantalla de bloqueo biométrico por encima de toda la interfaz
        outerRoot.addView(biometricGate.buildOverlayView())

        setContentView(outerRoot)

        btnConn.setOnClickListener { if (connected) onDisconnectManual() else onConnect() }
        btnVideo.setOnClickListener { if (analyzing) stopVideo() else onStartVideo() }
        btnTakeoff.setOnClickListener { onTakeoff() }
        btnLand.setOnClickListener { onLand() }
        btnFollow.setOnClickListener { toggleFollow() }
    }

    private fun toggleFullscreen() {
        fullscreen = !fullscreen
        rightPanel.visibility = if (fullscreen) View.GONE else View.VISIBLE
        btnMicFull.visibility = if (fullscreen) View.VISIBLE else View.GONE
        btnLandQuick.visibility = if (fullscreen && connected) View.VISIBLE else View.GONE
        btnFull.text = if (fullscreen) "☰  Controles" else "⛶  Pantalla completa"
        applyImmersiveFullscreen()
    }

    private fun confirmAutoFollow(accept: Boolean) {
        followPromptVisible = false
        confirmFollowBanner.visibility = View.GONE
        if (accept) {
            if (!analyzing) return
            following = true
            followPromptDismissed = false
            follow.reset()
            updateFollowButton()
            setStatus("Seguimiento automático activo")
        } else {
            followPromptDismissed = true
            setStatus("Seguimiento rechazado (podés activarlo manualmente)")
        }
    }

    private fun hideConfirmBanner() {
        followPromptVisible = false
        confirmFollowBanner.visibility = View.GONE
    }

    private fun setStatus(s: String) = ui.post { tvEstado.text = "Estado: $s" }

    // ---------------------------------------------------------------- Voz

    private fun onMicPressed() {
        if (!biometricGate.isUnlocked) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingVoiceStart = true
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO)
            return
        }
        voiceManager.toggleListening()
    }

    private fun updateMicButtons(listening: Boolean) {
        // Activo (escuchando) = verde; inactivo = rojo
        val color = if (listening) Color.parseColor("#3F8B4C") else Color.parseColor("#D32F2F")
        val stroke = if (listening) Color.WHITE else 0
        btnMic.background = rounded(color, 22, stroke)
        btnMicFull.background = rounded(color, 21, stroke)
    }

    private fun updateConnectButton() {
        if (connected) {
            btnConn.text = "DESCONECTAR"
            btnConn.background = rounded(Color.parseColor("#3F8B4C"), 26)
        } else {
            btnConn.text = "CONECTAR AL TELLO"
            btnConn.background = rounded(Color.parseColor("#C62828"), 26)
        }
    }

    private val batteryRunnable = object : Runnable {
        override fun run() {
            if (!connected) return
            val bat = client?.lastBattery
            updateBatteryUi(bat)
            if (bat != null) checkLowBatteryAlert(bat)
            ui.postDelayed(this, 1000L)
        }
    }

    private fun updateBatteryUi(bat: Int?) {
        if (!connected) {
            tvBatteryHud.visibility = View.GONE
            tvBateria.text = "Batería: --"
            tvBateria.setTextColor(Color.parseColor("#A9A3A1"))
            return
        }
        tvBatteryHud.visibility = View.VISIBLE
        if (bat == null) {
            tvBatteryHud.text = "BAT --%"
            tvBatteryHud.background = rounded(Color.parseColor("#CC263238"), 20, Color.parseColor("#90A4AE"))
            tvBateria.text = "Batería: leyendo…"
            tvBateria.setTextColor(Color.parseColor("#C9C4C2"))
            return
        }
        val colorHex = when {
            bat <= 20 -> "#EF5350"
            bat <= 35 -> "#FFB74D"
            else -> "#4CAF50"
        }
        val colorInt = Color.parseColor(colorHex)
        tvBatteryHud.text = "BAT $bat%"
        tvBatteryHud.setTextColor(Color.WHITE)
        tvBatteryHud.background = rounded(Color.parseColor("#CC1E1A19"), 20, colorInt)
        tvBateria.text = "Batería: $bat%"
        tvBateria.setTextColor(colorInt)
    }

    private fun checkLowBatteryAlert(bat: Int) {
        if (isFinishing || isDestroyed) return
        if (bat <= 10 && !lowBatWarned10) {
            lowBatWarned10 = true
            lowBatWarned20 = true
            showLowBatteryDialog(bat, critical = true)
        } else if (bat <= 20 && !lowBatWarned20) {
            lowBatWarned20 = true
            showLowBatteryDialog(bat, critical = false)
        }
    }

    private fun showLowBatteryDialog(bat: Int, critical: Boolean) {
        val title = if (critical) "Batería crítica ($bat%)" else "Batería baja ($bat%)"
        val msg = if (critical) {
            "Al dron le queda solo $bat% de batería y está por apagarse. Tocá ATERRIZAR AHORA para bajarlo de forma segura."
        } else {
            "Al dron le queda $bat% de batería. Te recomendamos aterrizar antes de que se apague."
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(msg)
            .setPositiveButton("ATERRIZAR AHORA") { _, _ -> onLand() }
            .setNegativeButton("Seguir", null)
            .show()
    }

    private fun executeVoiceAction(action: VoiceAction, spoken: String) {
        tvVoz.text = "Voz: \"$spoken\" → ${action.label}"
        when (action) {
            VoiceAction.CONNECT -> if (!connected && btnConn.isEnabled) onConnect()
            VoiceAction.DISCONNECT -> if (connected) onDisconnectManual()
            VoiceAction.START_VIDEO -> if (!analyzing && btnVideo.isEnabled) onStartVideo()
            VoiceAction.STOP_VIDEO -> if (analyzing) stopVideo()
            VoiceAction.VIDEO_TOGGLE -> if (analyzing) stopVideo() else if (btnVideo.isEnabled) onStartVideo()
            VoiceAction.TAKEOFF -> onTakeoff()
            VoiceAction.LAND -> onLand()
            VoiceAction.FOLLOW_ON -> if (!following) confirmAutoFollow(true)
            VoiceAction.FOLLOW_OFF -> {
                hideConfirmBanner()
                if (following) toggleFollow()
            }
            VoiceAction.FOLLOW_TOGGLE -> toggleFollow()
            VoiceAction.FULLSCREEN_EXIT -> if (fullscreen) toggleFullscreen()
            VoiceAction.FULLSCREEN_TOGGLE -> toggleFullscreen()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_SPEECH_FALLBACK && resultCode == RESULT_OK) {
            val matches = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS).orEmpty()
            voiceManager.handleResults(matches)
        }
    }

    // ---------------------------------------------------------------- GPS y Permisos

    private fun requestGpsAndNotificationPermissions() {
        val needed = mutableListOf<String>()
        if (!gpsManager.hasLocationPermission()) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
            needed.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), REQ_GPS_NOTIF)
        } else {
            gpsManager.startTracking()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQ_AUDIO -> {
                if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                    if (pendingVoiceStart) {
                        pendingVoiceStart = false
                        voiceManager.startListening()
                    }
                } else {
                    pendingVoiceStart = false
                    tvVoz.text = "Voz: permiso de micrófono denegado"
                }
            }
            REQ_GPS_NOTIF -> {
                if (gpsManager.hasLocationPermission()) {
                    gpsManager.startTracking()
                } else {
                    tvGps.text = "GPS: permiso de ubicación denegado"
                }
            }
            REQ_SMS -> {
                val phone = pendingSmsPhone
                pendingSmsPhone = null
                if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED && phone != null) {
                    gpsManager.setEmergencyPhone(phone)
                    updateGpsLabel(gpsManager.lastLocation)
                } else {
                    setStatus("SMS automático desactivado (permiso denegado)")
                    updateGpsLabel(gpsManager.lastLocation)
                }
            }
        }
    }

    private fun updateGpsLabel(loc: Location?) = ui.post {
        val phoneTag = if (gpsManager.getEmergencyPhone().isNotEmpty()) " • SMS ON" else ""
        if (loc != null) {
            val acc = if (loc.hasAccuracy()) " (±${loc.accuracy.toInt()}m)" else ""
            tvGps.text = String.format(
                Locale.US,
                "GPS: %.5f, %.5f%s%s",
                loc.latitude, loc.longitude, acc, phoneTag
            )
            tvGps.setTextColor(Color.parseColor("#A5D6A7"))
        } else if (!gpsManager.hasLocationPermission()) {
            tvGps.text = "GPS: falta permiso de ubicación"
            tvGps.setTextColor(Color.parseColor("#FFB74D"))
        } else if (!gpsManager.isGpsEnabled()) {
            tvGps.text = "GPS: desactivado en el celular"
            tvGps.setTextColor(Color.parseColor("#FFB74D"))
        } else {
            tvGps.text = "GPS: buscando satélites…$phoneTag"
            tvGps.setTextColor(Color.parseColor("#C9C4C2"))
        }
    }

    private fun showGpsConfigDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
        }
        val currentLoc = gpsManager.lastLocation
        val liveStr = when {
            currentLoc != null -> String.format(Locale.US, "GPS actual: %.6f, %.6f", currentLoc.latitude, currentLoc.longitude)
            !gpsManager.isGpsEnabled() -> "GPS actual: activá la Ubicación del celular"
            else -> "GPS actual: buscando señal…"
        }
        box.addView(TextView(this).apply {
            text = "$liveStr\n\nPoné tu número para recibir por SMS la ubicación del dron cuando se desconecte:"
            textSize = 14f
        })
        val input = EditText(this).apply {
            hint = "Ej: 1130759050 (sin 0, sin 15, sin +54)"
            inputType = InputType.TYPE_CLASS_PHONE
            setText(gpsManager.getEmergencyPhone())
        }
        box.addView(input)
        box.addView(TextView(this).apply {
            text = "(Opcional: si lo dejás vacío, igual te avisa en pantalla)"
            textSize = 11f
        })

        val lastLost = gpsManager.getSavedLastLostReport()
        if (lastLost != null) {
            box.addView(TextView(this).apply {
                text = "\nÚltima ubicación guardada:\n${lastLost.coordsText()} (${lastLost.timestampText})"
                textSize = 12f
            })
        }

        val builder = AlertDialog.Builder(this)
            .setTitle("Ubicación del dron (GPS)")
            .setView(box)
            .setPositiveButton("Guardar") { _, _ ->
                val phone = input.text.toString().trim()
                if (phone.isEmpty()) {
                    gpsManager.setEmergencyPhone("")
                    updateGpsLabel(gpsManager.lastLocation)
                } else if (gpsManager.hasSmsPermission()) {
                    gpsManager.setEmergencyPhone(phone)
                    updateGpsLabel(gpsManager.lastLocation)
                } else {
                    pendingSmsPhone = phone
                    ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.SEND_SMS), REQ_SMS)
                }
            }
            .setNegativeButton("Cerrar", null)

        if (lastLost != null) {
            builder.setNeutralButton("Ver última en Mapa") { _, _ ->
                gpsManager.openInMaps(lastLost)
            }
        }
        builder.show()
    }

    private fun showDisconnectAlertDialog(report: DisconnectReport) {
        if (isFinishing || isDestroyed) return
        val phone = gpsManager.getEmergencyPhone()
        val extraSms = when {
            report.smsSentTo != null -> "\n\nIntentando enviar SMS a: ${report.smsSentTo}"
            report.smsError != null -> "\n\nAviso SMS: ${report.smsError}"
            else -> ""
        }
        val builder = AlertDialog.Builder(this)
            .setTitle("Conexión cortada con el dron")
            .setMessage(report.shareMessage() + extraSms)
            .setNegativeButton("Cerrar", null)

        if (report.latitude != null && report.longitude != null) {
            builder.setPositiveButton("Abrir en Mapa") { _, _ ->
                gpsManager.openInMaps(report)
            }
            if (phone.isNotEmpty()) {
                builder.setNeutralButton("Abrir app SMS") { _, _ ->
                    gpsManager.openSmsApp(phone, report)
                }
            } else {
                builder.setNeutralButton("Enviar / Compartir") { _, _ ->
                    gpsManager.shareCoordinates(report)
                }
            }
        } else {
            if (phone.isNotEmpty()) {
                builder.setPositiveButton("Abrir app SMS") { _, _ ->
                    gpsManager.openSmsApp(phone, report)
                }
            }
            builder.setNeutralButton("Enviar / Compartir") { _, _ ->
                gpsManager.shareCoordinates(report)
            }
        }
        builder.show()
    }

    // ---------------------------------------------------------------- Red

    /** Vincula el proceso a la red Wi-Fi del Tello (aunque no tenga internet). */
    private fun bindToWifi(done: (Network?) -> Unit) {
        netCb?.let { try { cm.unregisterNetworkCallback(it) } catch (_: Exception) {} }
        var finished = false
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                cm.bindProcessToNetwork(network)
                if (!finished) { finished = true; ui.post { done(network) } }
            }
            override fun onUnavailable() {
                if (!finished) { finished = true; ui.post { done(null) } }
            }
            override fun onLost(network: Network) {
                if (connected) {
                    ui.post { handleConnectionLost("Se perdió la conexión Wi-Fi con el dron") }
                }
            }
        }
        netCb = cb
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        try {
            cm.requestNetwork(req, cb, 6000)
        } catch (e: Exception) {
            if (!finished) { finished = true; done(null) }
        }
    }

    private fun onConnect() {
        btnConn.isEnabled = false
        setStatus("Conectando…")
        bindToWifi { net ->
            Thread {
                connected = false
                client?.close()
                val c = TelloClient(net)
                val ok = try { c.open(); c.handshake() } catch (e: Exception) { false }
                ui.post {
                    btnConn.isEnabled = true
                    if (ok) {
                        client = c
                        connected = true
                        lowBatWarned20 = false
                        lowBatWarned10 = false
                        updateConnectButton()
                        if (fullscreen) btnLandQuick.visibility = View.VISIBLE
                        setStatus("Conectado al Tello")
                        c.startConnectionMonitor {
                            ui.post { handleConnectionLost("El dron dejó de responder") }
                        }
                        // Consulta inicial de batería para mostrarla de inmediato en pantalla
                        Thread {
                            c.sendQuery("battery?", 2000)?.trim()?.toIntOrNull()?.let { b ->
                                ui.post {
                                    if (connected) {
                                        updateBatteryUi(b)
                                        checkLowBatteryAlert(b)
                                    }
                                }
                            }
                        }.start()
                        ui.removeCallbacks(batteryRunnable)
                        ui.post(batteryRunnable)
                    } else {
                        c.close()
                        connected = false
                        updateConnectButton()
                        updateBatteryUi(null)
                        btnLandQuick.visibility = View.GONE
                        setStatus("No se pudo conectar" + if (net == null) " (sin Wi-Fi del Tello)" else "")
                    }
                }
            }.start()
        }
    }

    /** Desconexión manual desde el botón verde "DESCONECTAR" o por voz ("desconectar"): también envía ubicación GPS. */
    private fun onDisconnectManual() {
        if (!connected) return
        val lastBat = client?.lastBattery
        val lastH = client?.lastHeightCm

        connected = false
        ui.removeCallbacks(batteryRunnable)
        btnLandQuick.visibility = View.GONE
        updateConnectButton()
        updateBatteryUi(null)

        following = false
        follow.reset()
        updateFollowButton()
        hideConfirmBanner()

        if (analyzing) stopVideo()
        client?.setRc(0, 0, 0, 0)
        client?.close()
        client = null
        netCb?.let { try { cm.unregisterNetworkCallback(it) } catch (_: Exception) {} }
        netCb = null
        try { cm.bindProcessToNetwork(null) } catch (_: Exception) {}
        setStatus("Desconectado — enviando ubicación GPS")
        gpsManager.onDroneDisconnected("Desconexión del dron", lastBat, lastH)
    }

    /** Se dispara cuando se corta la conexión con el dron (por Wi-Fi o pérdida de respuesta). */
    private fun handleConnectionLost(reason: String) {
        if (!connected) return
        connected = false
        ui.removeCallbacks(batteryRunnable)
        btnLandQuick.visibility = View.GONE
        updateConnectButton()
        updateBatteryUi(null)

        val lastBat = client?.lastBattery
        val lastH = client?.lastHeightCm

        following = false
        follow.reset()
        updateFollowButton()
        hideConfirmBanner()

        if (analyzing) {
            analyzing = false
            firstFrame = false
            decoder?.stop()
            decoder = null
            placeholder.visibility = View.VISIBLE
            overlay.setBox(null, BMP_W, BMP_H)
            btnVideo.text = "INICIAR ANÁLISIS DE VIDEO"
            tvPersona.text = "Persona: sin análisis"
        }

        client?.close()
        client = null

        try { cm.bindProcessToNetwork(null) } catch (_: Exception) {}

        setStatus("Desconectado ($reason) — enviando GPS")
        gpsManager.onDroneDisconnected(reason, lastBat, lastH)
    }

    // ---------------------------------------------------------------- Video + análisis

    private fun createDecoder(): H264VideoDecoder = H264VideoDecoder().apply {
        onFirstFrame = {
            ui.post {
                firstFrame = true
                placeholder.visibility = View.GONE
                setStatus("Video en vivo")
            }
        }
        onError = { msg -> setStatus("Error de video: $msg") }
        onFatalRestart = {
            ui.post {
                if (!analyzing) return@post
                val st = surfaceTex ?: tv.surfaceTexture ?: return@post
                try {
                    decoder?.stop()
                    val fresh = createDecoder()
                    fresh.start(st)
                    decoder = fresh
                    setStatus("Video en vivo (reconectado)")
                } catch (e: Exception) {
                    setStatus("Error de video: ${e.message ?: "reinicio fallido"}")
                }
            }
        }
    }

    private fun onStartVideo() {
        val c = client
        if (!connected || c == null) { setStatus("Primero conectá al Tello"); return }
        val st = surfaceTex ?: tv.surfaceTexture
        if (st == null) { setStatus("Superficie de video no lista"); return }
        btnVideo.isEnabled = false
        setStatus("Activando cámara…")
        try {
            startVideo(c, st)
        } catch (e: Exception) {
            btnVideo.isEnabled = true
            setStatus("Error de video: ${e.message}")
            return
        }
        Thread {
            var ok = c.sendWait("streamon", 5000)
            if (!ok) ok = c.sendWait("streamon", 5000)
            ui.post {
                btnVideo.isEnabled = true
                if (!ok) {
                    stopVideo()
                    setStatus("No se pudo activar la cámara")
                }
            }
        }.start()
    }

    private fun startVideo(c: TelloClient, st: SurfaceTexture) {
        val d = createDecoder()
        d.start(st)
        decoder = d
        c.startVideo { f -> decoder?.feed(f) }
        analyzing = true
        firstFrame = false
        retried = false
        followPromptDismissed = false
        consecutivePersonFrames = 0
        hideConfirmBanner()
        videoStartMs = System.currentTimeMillis()
        btnVideo.text = "DETENER ANÁLISIS DE VIDEO"
        tvPersona.text = "Persona: buscando…"
        ui.removeCallbacks(analysisRunnable)
        ui.post(analysisRunnable)
    }

    private fun stopVideo() {
        analyzing = false
        firstFrame = false
        following = false
        follow.reset()
        updateFollowButton()
        hideConfirmBanner()
        followPromptDismissed = false
        consecutivePersonFrames = 0
        client?.let {
            it.stopVideo()
            it.sendAsync("streamoff")
            it.setRc(0, 0, 0, 0)
        }
        decoder?.stop()
        decoder = null
        placeholder.visibility = View.VISIBLE
        overlay.setBox(null, BMP_W, BMP_H)
        btnVideo.text = "INICIAR ANÁLISIS DE VIDEO"
        tvPersona.text = "Persona: sin análisis"
        if (connected) setStatus("Conectado al Tello")
    }

    private val analysisRunnable = object : Runnable {
        override fun run() {
            if (!analyzing) return
            if (!firstFrame) {
                val c = client
                val pk = c?.videoPackets ?: 0L
                val el = System.currentTimeMillis() - videoStartMs
                if (pk == 0L && el > 4000) {
                    tvEstado.text = "Estado: sin paquetes de video (puerto 11111). Revisá el Wi-Fi del Tello"
                } else {
                    tvEstado.text = "Estado: esperando video… paquetes: $pk"
                }
                if (pk > 50 && el > 5000 && !retried) {
                    retried = true
                    val st = tv.surfaceTexture
                    if (st != null) {
                        try {
                            decoder?.stop()
                            val d = createDecoder()
                            d.start(st)
                            decoder = d
                        } catch (e: Exception) {
                            tvEstado.text = "Estado: error de video: ${e.message}"
                        }
                    }
                }
            }
            if (tv.isAvailable && firstFrame && !detecting) {
                val bmp = analysisBitmap ?: Bitmap.createBitmap(BMP_W, BMP_H, Bitmap.Config.ARGB_8888).also {
                    analysisBitmap = it
                }
                val captured = try { tv.getBitmap(bmp) } catch (_: Exception) { null }
                if (captured != null) {
                    detecting = true
                    tracker.analyze(captured) { rect ->
                        detecting = false
                        if (analyzing) onPerson(rect)
                    }
                }
            }
            // 220 ms (~4.5 Hz): seguimiento ágil sin interferir con el decodificador de video
            ui.postDelayed(this, 220)
        }
    }

    private fun onPerson(rect: android.graphics.Rect?) {
        overlay.setBox(rect, BMP_W, BMP_H)
        tvPersona.text = if (rect != null) "Persona: detectada" else "Persona: no detectada"

        val now = System.currentTimeMillis()
        if (rect != null) {
            lastPersonSeenMs = now
            consecutivePersonFrames++
            // Al detectar una persona de forma estable (2 cuadros), pide confirmación para seguirla
            if (!following && !followPromptVisible && !followPromptDismissed && consecutivePersonFrames >= 2) {
                followPromptVisible = true
                confirmFollowBanner.visibility = View.VISIBLE
            }
        } else {
            consecutivePersonFrames = 0
            // Si la persona desapareció por más de 3 s, oculta el aviso y permite preguntar nuevamente luego
            if (now - lastPersonSeenMs > 3000L) {
                followPromptDismissed = false
                if (followPromptVisible) hideConfirmBanner()
            }
        }

        val c = client ?: return
        if (following) {
            val cmd = follow.compute(rect, BMP_W, BMP_H)
            c.setRc(cmd.lr, cmd.fb, cmd.ud, cmd.yaw)
        }
    }

    // ---------------------------------------------------------------- Vuelo

    private fun onTakeoff() {
        val c = client
        if (!connected || c == null) { setStatus("Primero conectá al Tello"); return }
        if (takingOff) return
        takingOff = true
        btnTakeoff.isEnabled = false
        setStatus("Despegando…")
        Thread {
            val ok = try { c.takeoff() } finally {
                takingOff = false
                ui.post { btnTakeoff.isEnabled = true }
            }
            setStatus(if (ok) "En vuelo" else "Error al despegar")
        }.start()
    }

    private fun onLand() {
        val c = client
        if (!connected || c == null) { setStatus("Primero conectá al Tello"); return }
        following = false
        updateFollowButton()
        hideConfirmBanner()
        follow.reset()
        setStatus("Aterrizando…")
        Thread {
            val ok = c.land()
            setStatus(if (ok) "Aterrizado" else "Error al aterrizar")
        }.start()
    }

    private fun toggleFollow() {
        if (!following && !analyzing) {
            setStatus("Iniciá el análisis de video primero")
            return
        }
        following = !following
        follow.reset()
        if (following) {
            hideConfirmBanner()
            followPromptDismissed = false
        } else {
            client?.setRc(0, 0, 0, 0)
        }
        updateFollowButton()
    }

    private fun updateFollowButton() {
        btnFollow.text = "SEGUIMIENTO AUTOMÁTICO: " + if (following) "ON" else "OFF"
        btnFollow.background = rounded(
            if (following) Color.parseColor("#3F8B4C") else Color.parseColor("#201C1B"),
            26, Color.parseColor("#8A7B33")
        )
    }

    // ---------------------------------------------------------------- Ciclo de vida

    override fun onDestroy() {
        super.onDestroy()
        connected = false
        analyzing = false
        ui.removeCallbacksAndMessages(null)
        biometricGate.destroy()
        voiceManager.destroy()
        gpsManager.stopTracking()
        tracker.close()
        try { analysisBitmap?.recycle() } catch (_: Exception) {}
        analysisBitmap = null
        client?.setRc(0, 0, 0, 0)
        decoder?.stop()
        client?.close()
        netCb?.let { try { cm.unregisterNetworkCallback(it) } catch (_: Exception) {} }
        try { cm.bindProcessToNetwork(null) } catch (_: Exception) {}
    }
}
