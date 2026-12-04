package com.dron.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.text.Normalizer
import java.util.Locale

enum class VoiceAction(val label: String) {
    CONNECT("Conectar al Tello"),
    DISCONNECT("Desconectar"),
    START_VIDEO("Iniciar análisis de video"),
    STOP_VIDEO("Detener análisis de video"),
    VIDEO_TOGGLE("Análisis de video"),
    TAKEOFF("Despegar"),
    LAND("Aterrizar"),
    FOLLOW_ON("Activar seguimiento automático"),
    FOLLOW_OFF("Desactivar seguimiento automático"),
    FOLLOW_TOGGLE("Seguimiento automático"),
    FULLSCREEN_EXIT("Salir de pantalla completa"),
    FULLSCREEN_TOGGLE("Pantalla completa")
}

/**
 * Controlador de reconocimiento de voz para accionar todos los botones de DronAU.
 * Usa SpeechRecognizer con preferencia offline (esencial cuando el Wi-Fi está conectado al Tello sin internet).
 */
class VoiceCommandManager(
    private val context: Context,
    private val onListeningChanged: (Boolean) -> Unit,
    private val onFeedback: (String) -> Unit,
    private val onCommand: (VoiceAction, String) -> Unit,
    private val onFallbackIntent: (Intent) -> Unit
) {

    private var recognizer: SpeechRecognizer? = null
    private var retryStage = 0
    var isListening: Boolean = false
        private set

    fun buildRecognizerIntent(stage: Int = 0): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
        putExtra(RecognizerIntent.EXTRA_PROMPT, "Decí un comando (ej: al infinito y más allá, aterrizar…)")
        when (stage) {
            0 -> {
                val lang = Locale.getDefault().toLanguageTag()
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
            1 -> {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "es-ES")
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
            else -> {
                // Etapa 2: usa el idioma/motor por defecto de Android sin forzar offline
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
            }
        }
    }

    fun toggleListening() {
        if (isListening) {
            stopListening()
        } else {
            startListening()
        }
    }

    fun startListening() {
        if (isListening) return
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            onFeedback("Usando reconocimiento del sistema…")
            onFallbackIntent(buildRecognizerIntent())
            return
        }

        ensureRecognizer()
        retryStage = 0
        setListening(true)
        onFeedback("Escuchando comando de voz…")
        try {
            recognizer?.startListening(buildRecognizerIntent(retryStage))
        } catch (e: Exception) {
            setListening(false)
            onFeedback("No se pudo iniciar el micrófono: ${e.message}")
        }
    }

    fun stopListening() {
        if (!isListening) return
        setListening(false)
        try {
            recognizer?.stopListening()
            recognizer?.cancel()
        } catch (_: Exception) {}
        onFeedback("Micrófono detenido")
    }

    private fun setListening(active: Boolean) {
        isListening = active
        onListeningChanged(active)
    }

    private fun ensureRecognizer() {
        if (recognizer != null) return
        recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    onFeedback("Escuchando… decí un comando")
                }

                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onEndOfSpeech() {
                    onFeedback("Procesando comando…")
                }

                override fun onError(error: Int) {
                    // Código 12 (LANGUAGE_NOT_SUPPORTED) o 13 (LANGUAGE_UNAVAILABLE):
                    // reintentamos automáticamente con es-ES y luego con el motor estándar
                    if ((error == 12 || error == 13) && retryStage < 2) {
                        retryStage++
                        try {
                            recognizer?.startListening(buildRecognizerIntent(retryStage))
                            return
                        } catch (_: Exception) {}
                    }
                    setListening(false)
                    val msg = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH -> "No se reconoció ningún comando. Probá de nuevo."
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No se escuchó voz. Tocá el micrófono e intentá otra vez."
                        SpeechRecognizer.ERROR_AUDIO -> "Error al grabar audio del micrófono."
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Falta permiso de micrófono."
                        SpeechRecognizer.ERROR_NETWORK,
                        SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                            "Sin conexión para voz. Descargá Español sin conexión en Google."
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Reconocimiento ocupado, intentá en un segundo."
                        12, 13 -> "Idioma de voz no disponible sin conexión. Descargá Español en Ajustes de Google."
                        else -> "No se pudo reconocer la voz (código $error)."
                    }
                    onFeedback(msg)
                }

                override fun onResults(results: Bundle?) {
                    setListening(false)
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    handleResults(matches)
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                    if (!partial.isNullOrBlank()) {
                        onFeedback("Escuchando: \"$partial\"…")
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
    }

    fun handleResults(matches: List<String>) {
        if (matches.isEmpty()) {
            onFeedback("No se escuchó ningún comando.")
            return
        }
        val matched = matchCommand(matches)
        if (matched != null) {
            val (action, spoken) = matched
            onCommand(action, spoken)
        } else {
            val heard = matches.first()
            onFeedback("Comando no reconocido: \"$heard\"")
        }
    }

    fun destroy() {
        isListening = false
        try {
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Exception) {}
        recognizer = null
    }

    companion object {
        private val ACCENTS = Regex("\\p{InCombiningDiacriticalMarks}+")
        private val NON_ALNUM = Regex("[^a-z0-9 ]")
        private val SPACES = Regex("\\s+")

        fun normalize(raw: String): String {
            val nfd = Normalizer.normalize(raw.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            val noAccents = ACCENTS.replace(nfd, "")
            return SPACES.replace(NON_ALNUM.replace(noAccents, " "), " ").trim()
        }

        fun matchCommand(candidates: List<String>): Pair<VoiceAction, String>? {
            for (raw in candidates) {
                val text = normalize(raw)
                if (text.isEmpty()) continue
                val action = matchSingle(text)
                if (action != null) return Pair(action, raw)
            }
            return null
        }

        private fun hasAny(text: String, vararg phrases: String): Boolean {
            val padded = " $text "
            for (p in phrases) {
                if (padded.contains(" $p ")) return true
            }
            return false
        }

        private fun matchSingle(t: String): VoiceAction? {
            // 0) Guardas de seguridad contra negaciones
            if (hasAny(t, "no despegar", "no despega", "no volar", "no subir", "no aterrizar")) {
                return null
            }

            // 0.5) Desconectar (evaluado antes que conectar)
            if (hasAny(t, "desconectar al tello", "desconectar tello", "desconectar dron", "desconectar", "desconecta", "cortar conexion")) {
                return VoiceAction.DISCONNECT
            }

            // 1) Pantalla completa (primero salir para no confundir con entrar)
            if (hasAny(
                    t,
                    "salir de pantalla completa", "salir pantalla completa",
                    "cerrar pantalla completa", "quitar pantalla completa",
                    "sacar pantalla completa", "minimizar", "achicar"
                )
            ) return VoiceAction.FULLSCREEN_EXIT

            if (hasAny(t, "pantalla completa", "pantalla grande", "fullscreen", "maximizar", "agrandar")) {
                return VoiceAction.FULLSCREEN_TOGGLE
            }

            // 2) Seguimiento automático (OFF y ON explícitos antes del toggle)
            if (hasAny(
                    t,
                    "desactivar seguimiento", "detener seguimiento", "parar seguimiento",
                    "apagar seguimiento", "cortar seguimiento",
                    "seguimiento off", "seguimiento apagado", "seguimiento desactivado",
                    "seguimiento automatico off", "seguimiento automatico apagado",
                    "dejar de seguir", "no seguir"
                )
            ) return VoiceAction.FOLLOW_OFF

            if (hasAny(
                    t,
                    "activar seguimiento", "iniciar seguimiento", "encender seguimiento",
                    "prender seguimiento", "comenzar seguimiento",
                    "seguimiento on", "seguimiento encendido", "seguimiento activado",
                    "seguimiento automatico on", "seguimiento automatico encendido",
                    "seguir persona", "seguime", "sigueme", "seguir"
                )
            ) return VoiceAction.FOLLOW_ON

            if (hasAny(t, "seguimiento automatico", "seguimiento")) {
                return VoiceAction.FOLLOW_TOGGLE
            }

            // 3) Análisis de video (detener / iniciar / toggle)
            if (hasAny(
                    t,
                    "detener analisis", "detener video", "detener camara",
                    "parar analisis", "parar video", "parar camara",
                    "apagar video", "apagar camara", "cerrar video", "cerrar camara",
                    "cortar video", "desactivar video", "desactivar camara"
                )
            ) return VoiceAction.STOP_VIDEO

            if (hasAny(
                    t,
                    "iniciar analisis", "iniciar video", "iniciar camara",
                    "activar analisis", "activar video", "activar camara",
                    "encender video", "encender camara", "prender camara",
                    "abrir camara", "ver video", "ver camara", "empezar analisis"
                )
            ) return VoiceAction.START_VIDEO

            if (hasAny(t, "analisis de video", "analisis", "video", "camara")) {
                return VoiceAction.VIDEO_TOGGLE
            }

            // 4) Aterrizar (chequeamos antes o igual de claro por seguridad)
            if (hasAny(t, "aterrizar", "aterriza", "aterrizaje", "bajar", "baja", "descender", "emergencia")) {
                return VoiceAction.LAND
            }

            // 5) Despegar
            if (hasAny(
                    t,
                    "al infinito y mas alla", "infinito y mas alla", "al infinito",
                    "despegar", "despega", "despegue", "volar", "subir"
                )
            ) {
                return VoiceAction.TAKEOFF
            }

            // 6) Conectar al Tello
            if (hasAny(t, "conectar al tello", "conectar tello", "conectar dron", "conectar", "conecta", "conexion")) {
                return VoiceAction.CONNECT
            }

            return null
        }
    }
}
