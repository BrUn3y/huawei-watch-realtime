package com.brun3y.hrbridge

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.SurfaceView
import com.pedro.common.ConnectChecker
import com.pedro.encoder.input.gl.render.filters.`object`.ImageObjectFilterRender
import com.pedro.encoder.input.sources.audio.SilenceAudioSource
import android.util.Size
import com.pedro.library.rtmp.RtmpStream
import com.pedro.encoder.input.sources.video.Camera2Source
import com.pedro.encoder.input.sources.video.NoVideoSource
import com.pedro.encoder.input.video.CameraHelper
import kotlin.math.roundToInt

/**
 * Modo Instagram Live: envía por RTMPS directo a Instagram Live Producer,
 * sin servidor del proyecto ni computadora. Composición vertical 9:16
 * (720x1280@30, H.264) con cámara + overlay BPM/zona/gráfica dibujado en
 * un bitmap que se actualiza 2 veces/s y se compone con un filtro OpenGL
 * de RootEncoder (Apache-2.0). Pista AAC silenciosa (SilenceAudioSource):
 * nunca se pide RECORD_AUDIO ni se captura micrófono.
 *
 * Una sola captura de cámara en el proceso: [CameraOwner] coordina con
 * VideoStreamer (WebRTC); ambos modos nunca abren la cámara a la vez.
 *
 * Credenciales: llegan ya descifradas desde IgCredentialStore, viven solo
 * en memoria durante la sesión y nunca se escriben en logs, estado ni
 * notificaciones. Si Instagram rechaza las credenciales se detienen los
 * reintentos y la UI pide «Actualizar URL y clave» (la clave de Live
 * Producer se renueva cada uso). Si es caída de red, se reconecta con
 * backoff usando los datos de la sesión activa.
 *
 * Todo el trabajo corre en un hilo dedicado; la API pública solo encola.
 */
object InstagramLiveStreamer : ConnectChecker {

    private const val TAG = "IgLive"
    private const val WIDTH = 1280 // con rotation=90 la salida es 720x1280
    private const val HEIGHT = 720
    private const val BITRATE = 2_500_000
    private const val FPS = 30
    private const val I_FRAME_INTERVAL = 2
    private const val MAX_RETRIES = 10
    private const val CONNECT_TIMEOUT_MS = 25_000L

    private val thread = HandlerThread("ig-live").apply { start() }
    private val handler = Handler(thread.looper)

    // Estado confinado al hilo ig-live (salvo los @Volatile de BridgeState).
    private var stream: RtmpStream? = null
    private var overlayFilter: ImageObjectFilterRender? = null
    private var endpoint: String? = null
    private var frontCamera = true
    private var useCamera = true
    private var retries = 0
    private var previewView: SurfaceView? = null
    private val history = mutableListOf<Pair<Long, Int>>()
    private var sessionStartedAt = 0L
    @Volatile private var generation = 0
    @Volatile private var stage = "inicio"
    private val watchdog = Handler(Looper.getMainLooper())

    @Volatile var onStateChanged: (() -> Unit)? = null

    // Activo = enviando o intentándolo. ERROR/AUTH_ERROR no cuentan: si
    // contaran, tras un fallo (p. ej. cámara ocupada) el botón quedaba en
    // «Detener envío» y start() rechazaba reintentar.
    val isActive: Boolean
        get() = BridgeState.igState == BridgeState.IgState.CONNECTING ||
            BridgeState.igState == BridgeState.IgState.SENDING ||
            BridgeState.igState == BridgeState.IgState.RECONNECTING

    /**
     * Arranca el envío con el perfil elegido. [front] según preferencia
     * compartida con el video WebRTC. El resultado llega por BridgeState.
     *
     * Con cámara: RootEncoder valida la resolución contra la lista
     * SurfaceTexture de la cámara elegida y en dispositivos Camera2
     * LEGACY exige tamaño exacto de esa lista; 1280x720 fijo lanzaba
     * IllegalArgumentException («Unsupported resolution») en el teléfono
     * de Bruney. Por eso se eligen candidatas de las resoluciones
     * soportadas (16:9, cercanas a 720p, preferidas por ambas cámaras
     * para poder cambiar frontal/trasera) y se reintenta con la
     * siguiente si prepareVideo falla. Sin cámara NUNCA se instancia
     * Camera2Source: solo NoVideoSource + overlay.
     */
    /** Etapa visible en UI: si algo se cuelga, se sabe dónde. */
    private fun setStage(text: String) {
        stage = text
        Log.i(TAG, "Etapa Instagram Live: $text")
        setState(BridgeState.IgState.CONNECTING, "Instagram Live: $text…")
    }

    /**
     * Watchdog en el hilo principal: si en CONNECT_TIMEOUT_MS no llega
     * onConnectionSuccess ni error, se reporta la etapa donde quedó y se
     * libera. Corre fuera del hilo ig-live por si ese hilo está bloqueado
     * dentro de RootEncoder (prepare/startStream).
     */
    private fun armWatchdog(gen: Int) {
        watchdog.postDelayed({
            if (gen != generation) return@postDelayed
            if (BridgeState.igState != BridgeState.IgState.CONNECTING &&
                BridgeState.igState != BridgeState.IgState.RECONNECTING
            ) return@postDelayed
            val stuckStage = stage
            generation++
            handler.removeCallbacks(overlayTick)
            try {
                stream?.let {
                    if (it.isStreaming) it.stopStream()
                    if (it.isOnPreview) it.stopPreview()
                    it.release()
                }
            } catch (_: Exception) {
            }
            stream = null
            overlayFilter = null
            endpoint = null
            CameraOwner.release(CameraOwner.Owner.INSTAGRAM)
            setState(
                BridgeState.IgState.ERROR,
                "Instagram Live no conectó en " +
                    "${CONNECT_TIMEOUT_MS / 1000} s (quedó en: $stuckStage). " +
                    "Revisa tu red y que la URL/clave de Live Producer " +
                    "sean las de la sesión actual, y reintenta"
            )
        }, CONNECT_TIMEOUT_MS)
    }

    fun start(
        context: Context,
        profile: IgCredentialStore.Profile,
        front: Boolean,
        useCamera: Boolean = true
    ) {
        val appCtx = context.applicationContext
        handler.post {
            if (isActive) return@post
            // Cámara opcional: sin cámara no se adquiere el dueño, no se
            // abre el HAL ni hace falta permiso; se transmite solo la
            // composición dashboard tipo /live sobre NoVideoSource.
            if (useCamera &&
                !CameraOwner.acquire(CameraOwner.Owner.INSTAGRAM)) {
                setState(
                    BridgeState.IgState.ERROR,
                    "La cámara está en uso por el video WebRTC: apágalo primero"
                )
                return@post
            }
            val gen = ++generation
            armWatchdog(gen)
            setStage("preparando envío")
            frontCamera = front
            this.useCamera = useCamera
            endpoint = IgCredentialStore.endpoint(profile)
            retries = 0
            history.clear()
            sessionStartedAt = System.currentTimeMillis()
            val facing = if (front) CameraHelper.Facing.FRONT
                else CameraHelper.Facing.BACK
            val candidates = if (useCamera) {
                cameraCandidates(appCtx, facing)
            } else {
                // Sin cámara el codificador manda: 720p y, si el H.264
                // del teléfono lo rechaza, tamaños menores 16:9.
                listOf(Size(WIDTH, HEIGHT), Size(960, 540), Size(640, 360))
            }
            val tried = mutableListOf<String>()
            var lastError: String? = null
            for (size in candidates) {
                var stage = "preparar video"
                try {
                    val camera = if (useCamera) Camera2Source(appCtx) else null
                    // Facing ANTES de prepareVideo: la validación de
                    // resolución de RootEncoder usa la cámara actual de
                    // la fuente; sin iniciar, switchCamera solo cambia
                    // el facing (no abre el HAL todavía).
                    if (front && camera != null) {
                        try { camera.switchCamera() } catch (_: Exception) {}
                    }
                    val rtmp = RtmpStream(
                        appCtx, this, camera ?: NoVideoSource(),
                        SilenceAudioSource()
                    )
                    stream = rtmp
                    val fps = if (camera != null) {
                        cappedFps(camera, size, facing)
                    } else FPS
                    val bitrate = if (size.width > WIDTH) 3_500_000
                        else BITRATE
                    tried += "${size.width}x${size.height}"
                    setStage("preparando video ${size.width}x${size.height}" +
                        if (useCamera) "" else " sin cámara")
                    // Sin cámara ninguna fuente produce frames: sin
                    // forceRender el GL no renderiza, el encoder no
                    // emite y RTMP nunca publica (vista previa negra).
                    if (!useCamera) {
                        rtmp.getGlInterface().setForceRender(true, FPS)
                    }
                    val videoOk = rtmp.prepareVideo(
                        width = size.width,
                        height = size.height,
                        bitrate = bitrate,
                        fps = fps,
                        iFrameInterval = I_FRAME_INTERVAL,
                        rotation = 90
                    )
                    if (!videoOk) {
                        lastError = "prepareVideo devolvió false"
                        releaseAttempt()
                        continue
                    }
                    stage = "preparar audio silencioso"
                    setStage(stage)
                    if (!prepareSilentAudio(rtmp)) {
                        lastError = "prepareAudio devolvió false"
                        releaseAttempt()
                        continue
                    }
                    stage = "componer overlay"
                    setStage(stage)
                    val filter = ImageObjectFilterRender()
                    filter.setImage(drawOverlay())
                    filter.setScale(100f, 100f)
                    filter.setPosition(0f, 0f)
                    overlayFilter = filter
                    rtmp.getGlInterface().addFilter(filter)
                    BridgeState.igProfileName = profile.name
                    setState(
                        BridgeState.IgState.CONNECTING,
                        "Conectando con Instagram…" +
                            if (useCamera) {
                                " (cámara ${if (front) "frontal" else "trasera"}" +
                                    " ${size.width}x${size.height})"
                            } else " (sin cámara, solo dashboard)"
                    )
                    stage = "iniciar envío RTMPS"
                    setStage(stage)
                    rtmp.startStream(endpoint!!)
                    setStage("esperando conexión con Instagram")
                    // Vista previa DESPUÉS de startStream y decorativa:
                    // si falla, el envío sigue.
                    try {
                        previewView?.let { rtmp.startPreview(it) }
                    } catch (e: Exception) {
                        Log.w(TAG, "startPreview falló: " +
                            "${e.javaClass.simpleName}: ${e.message}")
                    }
                    handler.post(overlayTick)
                    return@post
                } catch (e: Exception) {
                    lastError = "$stage: ${e.javaClass.simpleName}" +
                        (e.message?.let { ": ${sanitize(it, profile)}" } ?: "")
                    Log.w(TAG, "Intento Instagram Live falló " +
                        "(${tried.lastOrNull()}): $lastError")
                    releaseAttempt()
                }
            }
            val detail = "Probé ${tried.joinToString(", ")}. " +
                "Último error: ${lastError ?: "desconocido"}."
            fail(
                if (useCamera) {
                    "No se pudo abrir la cámara " +
                        "${if (front) "frontal" else "trasera"} para " +
                        "Instagram Live. $detail Revisa el permiso de " +
                        "cámara, que ninguna otra app la esté usando, o " +
                        "apaga «Usar cámara» para transmitir solo el dashboard"
                } else {
                    "No se pudo iniciar el envío sin cámara. $detail"
                }
            )
        }
    }

    /** Libera el intento fallido sin soltar el dueño de cámara. */
    private fun releaseAttempt() {
        try {
            stream?.let {
                if (it.isStreaming) it.stopStream()
                if (it.isOnPreview) it.stopPreview()
                it.release()
            }
        } catch (_: Exception) {
        }
        stream = null
        overlayFilter = null
    }

    /**
     * Resoluciones candidatas desde la lista real de la cámara elegida:
     * exactas preferidas, luego 16:9 cercanas a 1280 de ancho (máx.
     * 1920), luego el aspecto más cercano a 16:9. Las soportadas por
     * frontal Y trasera van primero para que «Cambiar cámara» no rompa.
     * Si la consulta falla, candidatas fijas como último recurso.
     */
    private fun cameraCandidates(
        context: Context,
        facing: CameraHelper.Facing
    ): List<Size> {
        val probe = Camera2Source(context)
        val other = if (facing == CameraHelper.Facing.FRONT) {
            CameraHelper.Facing.BACK
        } else CameraHelper.Facing.FRONT
        val supported = try {
            probe.getCameraResolutions(facing)
        } catch (_: Exception) {
            emptyList()
        }
        val otherSupported = try {
            probe.getCameraResolutions(other).toSet()
        } catch (_: Exception) {
            emptySet()
        }
        val preferred = listOf(
            Size(1280, 720), Size(1920, 1080), Size(960, 540),
            Size(1600, 900), Size(854, 480), Size(1024, 576),
            Size(640, 360)
        )
        if (supported.isEmpty()) return preferred
        val usable = supported.distinct().filter {
            it.width % 2 == 0 && it.height % 2 == 0 &&
                it.width in 640..1920 && it.width > it.height
        }
        fun rank(size: Size): Triple<Int, Int, Int> {
            val both = if (size in otherSupported) 0 else 1
            val exact = preferred.indexOf(size)
            val aspect16x9 = size.width * 9 == size.height * 16
            return Triple(
                both,
                when {
                    exact >= 0 -> exact
                    aspect16x9 -> 100 + kotlin.math.abs(size.width - WIDTH) / 16
                    else -> 1000 +
                        (kotlin.math.abs(
                            size.width.toFloat() / size.height - 16f / 9f
                        ) * 100).toInt()
                },
                kotlin.math.abs(size.width - WIDTH)
            )
        }
        val ranked = usable.sortedWith(
            compareBy({ rank(it).first }, { rank(it).second }, { rank(it).third })
        )
        Log.i(TAG, "Resoluciones cámara $facing: " +
            supported.joinToString(", ") { "${it.width}x${it.height}" } +
            " | candidatas: " +
            ranked.take(5).joinToString(", ") { "${it.width}x${it.height}" })
        return ranked.take(5).ifEmpty { preferred }
    }

    /** FPS pedido acotado a lo que la cámara soporta en ese tamaño. */
    private fun cappedFps(
        camera: Camera2Source,
        size: Size,
        facing: CameraHelper.Facing
    ): Int {
        val max = try {
            camera.getMaxSupportedFps(size, facing)
        } catch (_: Exception) {
            0
        }
        return if (max in 10 until FPS) max else FPS
    }

    /** AAC silencioso con fallback de sample rate. */
    private fun prepareSilentAudio(rtmp: RtmpStream): Boolean {
        for (sampleRate in listOf(44_100, 48_000, 32_000)) {
            try {
                if (rtmp.prepareAudio(sampleRate, false, 64_000)) return true
            } catch (_: IllegalArgumentException) {
                // Probar el siguiente sample rate.
            }
        }
        return false
    }

    /** Quita endpoint/clave de cualquier mensaje de error visible. */
    private fun sanitize(
        message: String,
        profile: IgCredentialStore.Profile
    ): String {
        var clean = message
        endpoint?.let { if (it.isNotEmpty()) clean = clean.replace(it, "…") }
        if (profile.key.isNotEmpty()) clean = clean.replace(profile.key, "…")
        if (profile.url.isNotEmpty()) clean = clean.replace(profile.url, "…")
        return clean.take(160)
    }

    /** Detiene el envío y libera cámara/codificador. Idempotente. */
    fun stop() {
        generation++
        handler.post {
            handler.removeCallbacks(overlayTick)
            try {
                stream?.let {
                    if (it.isStreaming) it.stopStream()
                    if (it.isOnPreview) it.stopPreview()
                    it.release()
                }
            } catch (_: Exception) {
                // Liberar nunca debe crashear.
            }
            stream = null
            overlayFilter = null
            endpoint = null
            previewView = null
            CameraOwner.release(CameraOwner.Owner.INSTAGRAM)
            BridgeState.igProfileName = null
            setState(BridgeState.IgState.OFF, null)
        }
    }

    fun switchCamera(context: Context) {
        handler.post {
            if (!useCamera) return@post
            val camera = stream?.videoSource as? Camera2Source ?: return@post
            try {
                camera.switchCamera()
                frontCamera = !frontCamera
                BridgeState.videoFrontCamera = frontCamera
                context.applicationContext
                    .getSharedPreferences(BridgeService.PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(BridgeService.KEY_VIDEO_FRONT, frontCamera)
                    .apply()
                notifyChanged()
            } catch (_: Exception) {
                // Sin cámara activa no hay nada que cambiar.
            }
        }
    }

    /** Vista previa local en la app (misma captura que se transmite). */
    fun attachPreview(view: SurfaceView) {
        handler.post {
            previewView = view
            try {
                stream?.let { if (!it.isOnPreview) it.startPreview(view) }
            } catch (_: Exception) {
            }
        }
    }

    fun detachPreview(view: SurfaceView) {
        handler.post {
            if (previewView === view) previewView = null
            // La transmisión sigue sin vista previa (p. ej. al pasar a
            // Chrome): el FGS mantiene la captura.
            try {
                stream?.let { if (it.isOnPreview) it.stopPreview() }
            } catch (_: Exception) {
            }
        }
    }

    // ----------------------------------------------------- ConnectChecker

    override fun onConnectionStarted(url: String) {
        // Nunca registrar la URL: lleva la clave.
        handler.post {
            if (BridgeState.igState == BridgeState.IgState.CONNECTING) {
                setStage("conectando con Instagram (RTMPS)")
            }
        }
    }

    override fun onConnectionSuccess() {
        handler.post {
            generation++
            retries = 0
            setState(
                BridgeState.IgState.SENDING,
                "Enviando señal: pulsa «Iniciar directo» en Live Producer " +
                    "para hacerla pública"
            )
        }
    }

    override fun onConnectionFailed(reason: String) {
        handler.post {
            if (!isActive) return@post
            val lower = reason.lowercase()
            val authRejected = listOf(
                "auth", "401", "403", "netstream.publish.badname",
                "badname", "invalid stream", "stream key"
            ).any { lower.contains(it) }
            if (authRejected) {
                generation++
                stopInternal()
                setState(
                    BridgeState.IgState.AUTH_ERROR,
                    "Instagram rechazó las credenciales. Actualizar URL y clave " +
                        "(la clave se renueva cada vez que se usa)"
                )
                return@post
            }
            if (retries >= MAX_RETRIES) {
                stopInternal()
                setState(
                    BridgeState.IgState.ERROR,
                    "La conexión falló. Revisa tu red y el perfil guardado"
                )
                return@post
            }
            retries++
            armWatchdog(++generation)
            val delayMs = minOf(30_000L, 2_000L shl minOf(retries - 1, 4))
            setState(
                BridgeState.IgState.RECONNECTING,
                "Reconectando… (intento $retries)"
            )
            handler.postDelayed({
                if (!isActive) return@postDelayed
                try {
                    endpoint?.let { stream?.startStream(it) }
                } catch (_: Exception) {
                    onConnectionFailed("reconnect")
                }
            }, delayMs)
        }
    }

    override fun onNewBitrate(bitrate: Long) {
        // Sin UI de bitrate por ahora; no registrar nada sensible.
    }

    override fun onDisconnect() {
        handler.post {
            if (BridgeState.igState == BridgeState.IgState.SENDING ||
                BridgeState.igState == BridgeState.IgState.CONNECTING
            ) {
                onConnectionFailed("disconnect")
            }
        }
    }

    override fun onAuthError() {
        handler.post {
            stopInternal()
            setState(
                BridgeState.IgState.AUTH_ERROR,
                "Instagram rechazó las credenciales. Actualizar URL y clave " +
                    "(la clave se renueva cada vez que se usa)"
            )
        }
    }

    override fun onAuthSuccess() {
        // RTMPS de Instagram no usa auth RTMP clásica; nada que hacer.
    }

    // ------------------------------------------------------------ interno

    private fun stopInternal() {
        handler.removeCallbacks(overlayTick)
        try {
            stream?.let {
                if (it.isStreaming) it.stopStream()
                if (it.isOnPreview) it.stopPreview()
                it.release()
            }
        } catch (_: Exception) {
        }
        stream = null
        overlayFilter = null
        endpoint = null
        CameraOwner.release(CameraOwner.Owner.INSTAGRAM)
    }

    private fun fail(message: String) {
        generation++
        stopInternal()
        setState(BridgeState.IgState.ERROR, message)
    }

    private fun setState(state: BridgeState.IgState, status: String?) {
        BridgeState.igState = state
        BridgeState.igStatus = status
        notifyChanged()
    }

    private fun notifyChanged() {
        BridgeState.notifyChanged()
        onStateChanged?.invoke()
    }

    /** Actualiza historial propio + overlay 2 veces/s. */
    private val overlayTick = object : Runnable {
        override fun run() {
            if (!isActive) return
            val now = System.currentTimeMillis()
            BridgeState.bpm?.let { bpm ->
                if (now - BridgeState.lastSampleAt < 6_000) {
                    history.add(now to bpm)
                }
            }
            val cutoff = now - 10 * 60_000L
            while (history.isNotEmpty() && history.first().first < cutoff) {
                history.removeAt(0)
            }
            try {
                overlayFilter?.setImage(drawOverlay())
            } catch (_: Exception) {
                // Un frame de overlay perdido no tumba la transmisión.
            }
            handler.postDelayed(this, 500)
        }
    }

    /**
     * Composición 720x1280 que replica el layout de /live: hero con
     * gráfica + BPM gigante + badge EN VIVO + reloj, zona, tarjetas de
     * métricas, barras de zona y panel inferior (mapa/video). Con cámara,
     * los paneles son semitransparentes y la cámara se ve en el panel
     * inferior y tras el hero; sin cámara, fondo oscuro opaco neón y
     * solo dashboard (sin abrir la cámara).
     */
    private fun drawOverlay(): Bitmap {
        val w = 720
        val h = 1280
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val now = System.currentTimeMillis()
        val bpm = BridgeState.bpm
        val m = BridgeState.metrics
        val stale = bpm == null || now - BridgeState.lastSampleAt > 6_000
        val zoneIndex = m?.zoneIndex
        val zoneColor = Color.parseColor(ZONE_HEX[zoneIndex?.coerceIn(0, 4) ?: 0])
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val panel = if (useCamera) Color.argb(170, 3, 5, 9)
            else Color.parseColor("#070D16")
        val edge = Color.parseColor("#1B2330")
        val muted = Color.parseColor("#8B96A5")

        if (!useCamera) {
            canvas.drawColor(Color.parseColor("#030509"))
            // Resplandor neón del color de zona tras el hero.
            paint.color = zoneColor
            paint.alpha = 36
            canvas.drawCircle(w / 2f, 300f, 330f, paint)
            paint.alpha = 255
        }

        fun card(left: Float, top: Float, right: Float, bottom: Float) {
            paint.style = Paint.Style.FILL
            paint.color = panel
            canvas.drawRoundRect(RectF(left, top, right, bottom), 24f, 24f, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2f
            paint.color = edge
            canvas.drawRoundRect(RectF(left, top, right, bottom), 24f, 24f, paint)
            paint.style = Paint.Style.FILL
        }

        // Hero: gráfica 10 min + BPM (como /live).
        card(24f, 24f, w - 24f, 520f)
        if (history.size >= 2) {
            val minBpm = (history.minOf { it.second } - 10).coerceAtLeast(30)
            val maxBpm = history.maxOf { it.second } + 10
            val range = (maxBpm - minBpm).coerceAtLeast(20).toFloat()
            val left = 48f; val right = w - 48f
            val top = 250f; val bottom = 480f
            val t0 = now - 10 * 60_000L
            val path = Path()
            history.forEachIndexed { i, (ts, value) ->
                val x = left + (right - left) * ((ts - t0).toFloat() / 600_000f)
                val y = bottom - (bottom - top) * ((value - minBpm) / range)
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 7f
            paint.strokeJoin = Paint.Join.ROUND
            paint.color = zoneColor
            canvas.drawPath(path, paint)
            paint.style = Paint.Style.FILL
        }
        // Badge EN VIVO + reloj de sesión.
        paint.color = Color.parseColor("#FF4747")
        canvas.drawRoundRect(RectF(48f, 48f, 240f, 98f), 25f, 25f, paint)
        paint.color = Color.WHITE
        paint.textSize = 30f
        paint.isFakeBoldText = true
        canvas.drawText("● EN VIVO", 68f, 84f, paint)
        val elapsedSec = ((now - sessionStartedAt) / 1000).coerceAtLeast(0)
        paint.textAlign = Paint.Align.RIGHT
        canvas.drawText(
            "%d:%02d".format(elapsedSec / 60, elapsedSec % 60), w - 48f, 84f, paint
        )
        paint.textAlign = Paint.Align.LEFT
        // BPM gigante + zona.
        paint.color = if (stale) muted else zoneColor
        paint.textSize = 170f
        val bpmText = if (stale) "--" else bpm.toString()
        canvas.drawText(bpmText, 44f, 260f, paint)
        val bpmWidth = paint.measureText(bpmText)
        paint.textSize = 46f
        paint.color = Color.WHITE
        canvas.drawText("BPM", 60f + bpmWidth, 260f, paint)
        paint.textSize = 40f
        if (stale) {
            paint.color = Color.parseColor("#FFB02E")
            canvas.drawText("Sin señal del reloj", 48f, 320f, paint)
        } else {
            val zone = zoneIndex?.let { "Z${it + 1}" } ?: "—"
            val pct = m?.pctMax?.roundToInt()?.let { "$it% FC máx" } ?: ""
            paint.color = zoneColor
            canvas.drawText("$zone  $pct", 48f, 320f, paint)
        }

        // Tarjetas de métricas 3x3 (como /live).
        fun fmt(v: Double?, dec: Int = 0): String =
            v?.let { "%.${dec}f".format(it) } ?: "—"
        val cards = listOf(
            "PROMEDIO" to fmt(m?.avgBpm),
            "MÁXIMO" to (m?.maxBpm?.toString() ?: "—"),
            "MÍNIMO" to (m?.minBpm?.toString() ?: "—"),
            "KCAL" to fmt(m?.kcalTotal),
            "KCAL/MIN" to fmt(m?.kcalPerMin, 1),
            "% RESERVA" to fmt(m?.pctReserve),
            "TRIMP EDW." to fmt(m?.edwardsTrimp, 1),
            "TRIMP BAN." to fmt(m?.banisterTrimp, 1),
            "DERIVA %" to fmt(m?.driftPct, 1)
        )
        val gridTop = 544f
        val cellW = (w - 48f - 32f) / 3f
        val cellH = 104f
        cards.forEachIndexed { i, (label, value) ->
            val col = i % 3; val row = i / 3
            val left = 24f + col * (cellW + 16f)
            val top = gridTop + row * (cellH + 14f)
            card(left, top, left + cellW, top + cellH)
            paint.color = muted
            paint.textSize = 24f
            paint.isFakeBoldText = false
            canvas.drawText(label, left + 18f, top + 36f, paint)
            paint.color = Color.WHITE
            paint.textSize = 44f
            paint.isFakeBoldText = true
            canvas.drawText(value, left + 18f, top + 86f, paint)
        }

        // Barras de tiempo en zona Z1-Z5.
        val zonesTop = gridTop + 3 * (cellH + 14f) + 10f
        card(24f, zonesTop, w - 24f, zonesTop + 150f)
        val totalZone = m?.zoneSeconds?.sum()?.takeIf { it > 0 } ?: 1.0
        for (z in 0..4) {
            val y = zonesTop + 22f + z * 26f
            paint.color = Color.parseColor(ZONE_HEX[z])
            paint.textSize = 22f
            paint.isFakeBoldText = z == zoneIndex
            canvas.drawText("Z${z + 1}", 48f, y + 18f, paint)
            paint.color = edge
            canvas.drawRoundRect(RectF(110f, y, w - 150f, y + 16f), 8f, 8f, paint)
            val frac = ((m?.zoneSeconds?.getOrNull(z) ?: 0.0) / totalZone)
                .toFloat().coerceIn(0f, 1f)
            if (frac > 0f) {
                paint.color = Color.parseColor(ZONE_HEX[z])
                canvas.drawRoundRect(
                    RectF(110f, y, 110f + (w - 260f) * frac, y + 16f),
                    8f, 8f, paint
                )
            }
            paint.color = muted
            paint.textAlign = Paint.Align.RIGHT
            val secs = (m?.zoneSeconds?.getOrNull(z) ?: 0.0).toInt()
            canvas.drawText(
                "%d:%02d".format(secs / 60, secs % 60), w - 48f, y + 18f, paint
            )
            paint.textAlign = Paint.Align.LEFT
        }

        // Panel inferior mapa/video: con cámara es ventana transparente
        // (la cámara ocupa ese panel, como en /live con video); sin
        // cámara muestra ubicación/temperatura si se comparten.
        val envTop = zonesTop + 166f
        if (useCamera) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3f
            paint.color = zoneColor
            canvas.drawRoundRect(
                RectF(24f, envTop, w - 24f, h - 24f), 24f, 24f, paint
            )
            paint.style = Paint.Style.FILL
            paint.color = Color.argb(200, 3, 5, 9)
            canvas.drawRoundRect(
                RectF(48f, envTop + 18f, 330f, envTop + 62f), 22f, 22f, paint
            )
            paint.color = Color.WHITE
            paint.textSize = 26f
            canvas.drawText("● CÁMARA · EN VIVO", 68f, envTop + 50f, paint)
        } else {
            card(24f, envTop, w - 24f, h - 24f)
            paint.color = zoneColor
            paint.textSize = 30f
            paint.isFakeBoldText = true
            canvas.drawText("WRISTWAVE · SOLO DASHBOARD", 48f, envTop + 52f, paint)
            paint.color = muted
            paint.textSize = 28f
            paint.isFakeBoldText = false
            val loc = if (BridgeState.shareLocation) {
                BridgeState.locationStatus ?: "Ubicación compartida"
            } else "Ubicación apagada"
            val temp = BridgeState.tempC?.let { " · %.1f °C".format(it) } ?: ""
            canvas.drawText(loc + temp, 48f, envTop + 100f, paint)
        }
        return bitmap
    }

    private val ZONE_HEX = listOf(
        "#7D8AA0", "#3FA7FF", "#35D07F", "#FFB02E", "#FF4747"
    )
}
