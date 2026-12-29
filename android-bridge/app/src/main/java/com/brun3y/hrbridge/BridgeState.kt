package com.brun3y.hrbridge

/**
 * Estado compartido entre BridgeService (quien lo produce, en hilos de
 * Bluetooth/OkHttp) y MainActivity (quien lo muestra). Simple a propósito:
 * campos volátiles + un listener que la actividad registra mientras está
 * visible. Sin librerías de corrutinas ni flujos.
 */
object BridgeState {

    @Volatile var running: Boolean = false
    @Volatile var bpm: Int? = null
    @Volatile var status: String = "Detenido"
    @Volatile var sentCount: Int = 0

    /** Métricas de la sesión (snapshot inmutable, se renueva por muestra). */
    @Volatile var metrics: MetricsSnapshot? = null

    /**
     * Perfil personal vigente. MainActivity lo actualiza al editar los
     * ajustes y sube [profileVersion]; el servicio lo detecta en la
     * siguiente muestra y recalcula las métricas con el perfil nuevo.
     */
    @Volatile var profile: Profile = Profile.DEFAULT
    @Volatile var profileVersion: Int = 0

    /**
     * Compartir ubicación + temperatura (apagado por defecto). MainActivity
     * lo cambia con el interruptor y avisa al servicio por intent; el
     * servicio publica aquí el estado para la UI: última posición legible,
     * temperatura y si el celular tiene sensor de temperatura ambiente.
     */
    @Volatile var shareLocation: Boolean = false
    @Volatile var locationStatus: String? = null
    @Volatile var tempC: Double? = null
    @Volatile var hasTempSensor: Boolean? = null

    /**
     * Transmitir video WebRTC (apagado por defecto). [shareVideo] es la
     * intención del interruptor (persistida); la captura solo arranca con
     * el servicio corriendo y permiso CAMERA concedido. VideoStreamer
     * publica aquí si la cámara está activa ([videoActive], también en
     * vista previa local sin transmitir), cuántos espectadores hay
     * conectados, qué cámara se usa y el texto de estado/error visible.
     */
    @Volatile var shareVideo: Boolean = false
    @Volatile var videoActive: Boolean = false
    @Volatile var videoViewers: Int = 0
    @Volatile var videoFrontCamera: Boolean = true
    @Volatile var videoStatus: String? = null

    /** Epoch ms de la última muestra del reloj (para «sin señal»). */
    @Volatile var lastSampleAt: Long = 0L

    /**
     * Instagram Live (RTMPS directo, sin servidor): estado publicado por
     * InstagramLiveStreamer para la UI y la notificación. Nunca contiene
     * URL ni clave.
     */
    enum class IgState {
        OFF, CONNECTING, SENDING, RECONNECTING, AUTH_ERROR, ERROR
    }

    @Volatile var igState: IgState = IgState.OFF
    @Volatile var igStatus: String? = null
    @Volatile var igProfileName: String? = null

    /**
     * Credenciales de sesión sin guardar: solo en memoria, se limpian al
     * arrancar el envío y desaparecen al cerrar la app. Nunca persistir.
     */
    @Volatile var igSessionProfile: IgCredentialStore.Profile? = null

    /** Lo invoca el servicio tras cada cambio; la UI decide el hilo. */
    @Volatile var listener: (() -> Unit)? = null

    /**
     * Historial para la gráfica (epoch ms, bpm), últimos ~12 min. Vive aquí
     * y no en MainActivity para que sobreviva la recreación de la actividad
     * al girar el celular (vertical ↔ horizontal estilo dashboard): la
     * gráfica no se vacía y la sesión no se reinicia. Solo lo toca el hilo
     * de UI desde MainActivity.
     */
    val chartHistory = mutableListOf<Pair<Long, Int>>()

    fun notifyChanged() {
        listener?.invoke()
    }

    fun reset() {
        running = false
        bpm = null
        status = "Detenido"
        sentCount = 0
        // La intención de video (shareVideo) y la cámara elegida se
        // conservan; lo que se apaga al detener es la transmisión.
        videoViewers = 0
        if (!VideoStreamer.isCapturing) {
            videoActive = false
            videoStatus = null
        }
        // metrics se conserva: al detener queda el resumen de la sesión.
        notifyChanged()
    }
}
