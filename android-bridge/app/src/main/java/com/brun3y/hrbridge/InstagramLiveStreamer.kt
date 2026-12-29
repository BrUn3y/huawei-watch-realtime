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
import android.util.Log
import android.view.SurfaceView
import com.pedro.common.ConnectChecker
import com.pedro.encoder.input.gl.render.filters.`object`.ImageObjectFilterRender
import com.pedro.encoder.input.sources.audio.SilenceAudioSource
import com.pedro.library.rtmp.RtmpStream
import com.pedro.encoder.input.sources.video.Camera2Source
import com.pedro.encoder.input.sources.video.NoVideoSource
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
     */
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
            try {
                frontCamera = front
                this.useCamera = useCamera
                endpoint = IgCredentialStore.endpoint(profile)
                retries = 0
                history.clear()
                sessionStartedAt = System.currentTimeMillis()
                val camera = if (useCamera) Camera2Source(appCtx) else null
                val rtmp = RtmpStream(
                    appCtx, this, camera ?: NoVideoSource(), SilenceAudioSource()
                )
                stream = rtmp
                val videoOk = rtmp.prepareVideo(
                    WIDTH, HEIGHT, BITRATE, FPS, I_FRAME_INTERVAL, 90
                )
                val audioOk = rtmp.prepareAudio(44_100, false, 64_000)
                if (!videoOk || !audioOk) {
                    fail("Este celular no pudo preparar el codificador H.264/AAC")
                    return@post
                }
                // Overlay a pantalla completa: bitmap 720x1280 transparente
                // con BPM/zona/gráfica; la cámara se ve debajo.
                val filter = ImageObjectFilterRender()
                filter.setImage(drawOverlay())
                filter.setScale(100f, 100f)
                filter.setPosition(0f, 0f)
                overlayFilter = filter
                rtmp.getGlInterface().addFilter(filter)
                BridgeState.igProfileName = profile.name
                setState(BridgeState.IgState.CONNECTING, "Conectando con Instagram…")
                previewView?.let { rtmp.startPreview(it) }
                rtmp.startStream(endpoint!!)
                // Camera2Source arranca en trasera; cambiar a frontal solo
                // DESPUÉS de iniciar preview/stream: antes de init el
                // switch puede lanzar y tumbar todo el envío («No se pudo
                // abrir la cámara»). Si el cambio falla, se sigue con la
                // trasera en vez de cancelar el directo.
                if (frontCamera && camera != null) {
                    try {
                        camera.switchCamera()
                    } catch (e: Exception) {
                        Log.w(TAG, "switchCamera a frontal falló: " +
                            e.javaClass.simpleName)
                    }
                }
                handler.post(overlayTick)
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo iniciar Instagram Live: " +
                    "${e.javaClass.simpleName}: ${e.message}")
                fail("No se pudo abrir la cámara para Instagram Live " +
                    "(${e.javaClass.simpleName}). Revisa el permiso de " +
                    "cámara y que ninguna otra app la esté usando")
            }
        }
    }

    /** Detiene el envío y libera cámara/codificador. Idempotente. */
    fun stop() {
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
                setState(BridgeState.IgState.CONNECTING, "Conectando con Instagram…")
            }
        }
    }

    override fun onConnectionSuccess() {
        handler.post {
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
                // Credenciales rechazadas: parar reintentos y pedir nuevas.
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
