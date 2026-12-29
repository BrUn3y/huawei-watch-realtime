package com.brun3y.hrbridge

import android.content.Context
import android.util.Log
import org.json.JSONObject
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RendererCommon
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoEncoderFactory
import org.webrtc.VideoCodecInfo
import org.webrtc.VideoEncoder
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Video en vivo WebRTC de la cámara del celular hacia los espectadores del
 * dashboard / /live. Solo video, sin audio (nunca se pide RECORD_AUDIO ni se
 * crea pista de audio).
 *
 * Singleton de proceso a propósito: el servicio (BridgeService) es dueño de
 * la transmisión, pero MainActivity necesita adjuntar la vista previa de
 * encuadre a la MISMA captura que se está transmitiendo, y también poder
 * abrir una vista previa local sin servicio corriendo. Por eso hay tres
 * modos:
 *
 *  - [Mode.OFF]: sin captura, cámara apagada.
 *  - [Mode.PREVIEW_ONLY]: captura local para encuadrar. NO se anuncia nada
 *    por el WebSocket y NO se aceptan espectadores: nada sale del celular.
 *  - [Mode.STREAMING]: captura + anuncio {"type":"video","state":"on"} y un
 *    PeerConnection por espectador que mande "hello".
 *
 * Señalización (protocolo compartido con servidor/dashboard, no cambiar):
 * se envía {"type":"webrtc","from":"bridge","to":"viewer","viewerId":…,
 * "kind":"offer"|"ice"|"bye",…} por el WebSocket existente (lambda que
 * inyecta BridgeService en [signalSender]) y se recibe
 * {"from":"viewer","kind":"hello"|"answer"|"ice"|"bye","viewerId":…}.
 * Por cada "hello" se crea un PeerConnection nuevo (cerrando el anterior de
 * ese viewerId), se añade la pista local en modo sendonly y se manda la
 * oferta; el espectador responde con "answer" y ambos intercambian ICE.
 * Solo STUN público, sin TURN: en redes con NAT simétrico/CGNAT la conexión
 * puede no establecerse (limitación documentada en el README).
 *
 * Captura Camera2 (org.webrtc) 540x960@24 en vertical, frontal por defecto
 * conmutable a trasera, tope ~1.2 Mbps por espectador. Ojo: cada espectador
 * es un PeerConnection con su propio codificador, así que CPU/calor/datos
 * de subida escalan con el número de espectadores; por eso hay un máximo
 * de [MAX_VIEWERS] y los peers que quedan desconectados se cierran solos.
 *
 * Hilos (arreglo ANR v1.2.1): TODO el trabajo de cámara/WebRTC corre en un
 * único hilo dedicado ([executor]), nunca en el principal. Antes,
 * start/stop/attach/detach se ejecutaban en el hilo de UI bajo un lock:
 * stopCapture()/dispose()/renderer.release() pueden bloquear segundos si
 * el HAL de cámara se atasca (típico tras minutos transmitiendo, con el
 * celular caliente), y eso es exactamente el «la app no responde». Ahora
 * la API pública solo encola trabajo y avisa por callback; el estado
 * interno vive confinado en ese hilo, sin locks que puedan interbloquear
 * con los callbacks de cámara/PeerConnection (que también se reencolan
 * ahí). Los callbacks de resultado se invocan en el hilo de video: quien
 * toque UI debe saltar al hilo principal.
 */
object VideoStreamer {

    enum class Mode { OFF, PREVIEW_ONLY, STREAMING }

    @Volatile var mode: Mode = Mode.OFF
        private set

    val isStreaming: Boolean get() = mode == Mode.STREAMING
    val isCapturing: Boolean get() = mode != Mode.OFF

    /** Envía un mensaje de señalización por el WebSocket (lo pone el servicio). */
    @Volatile var signalSender: ((JSONObject) -> Unit)? = null

    /** Avisa al servicio para refrescar notificación/estado tras cambios. */
    @Volatile var onStateChanged: (() -> Unit)? = null

    /**
     * Único hilo dueño del estado de video. Daemon para no retener el
     * proceso; serializa arranque/parada/señalización sin locks.
     */
    private val executor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "WristWaveVideo").apply { isDaemon = true }
        }

    private fun post(block: () -> Unit) {
        try {
            executor.execute {
                try {
                    block()
                } catch (e: Exception) {
                    // Un fallo en el hilo de video jamás debe tumbar el
                    // puente de FC: se registra y el estado queda como esté.
                    Log.e(TAG, "Fallo en el hilo de video", e)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo encolar trabajo de video", e)
        }
    }

    // --- Estado confinado al hilo de video (salvo los @Volatile) ---
    private var factoryInitialized = false
    private var appContext: Context? = null
    private var eglBase: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var localTrack: VideoTrack? = null
    private var capturer: CameraVideoCapturer? = null
    private var previewRenderer: SurfaceViewRenderer? = null

    @Volatile private var frontCamera = true
    private val peers = mutableMapOf<String, PeerConnection>()

    /** Cierres diferidos de peers en DISCONNECTED, por viewerId. */
    private val disconnectTimers = mutableMapOf<String, ScheduledFuture<*>>()

    // ------------------------------------------------------------ Arranque

    /**
     * Arranca la transmisión (o sube una vista previa local a transmisión
     * reutilizando la captura), en el hilo de video. [onResult] recibe
     * true si la cámara quedó transmitiendo; el anuncio "video on" lo
     * manda BridgeService desde ese callback. El motivo de un false queda
     * en BridgeState.videoStatus.
     */
    fun startStreaming(
        context: Context,
        front: Boolean,
        onResult: (Boolean) -> Unit
    ) {
        val appCtx = context.applicationContext
        post {
            val ok = if (mode == Mode.STREAMING) {
                true
            } else if (!ensureCapture(appCtx, front)) {
                false
            } else {
                mode = Mode.STREAMING
                publishStatus()
                true
            }
            if (ok) notifyState()
            onResult(ok)
        }
    }

    /**
     * Captura local de encuadre sin transmitir: no anuncia y
     * [handleSignaling] ignora todo mientras no haya transmisión.
     */
    fun startPreviewOnly(
        context: Context,
        front: Boolean,
        onResult: (Boolean) -> Unit
    ) {
        val appCtx = context.applicationContext
        post {
            val ok = if (mode != Mode.OFF) {
                true // ya captura (preview o live)
            } else if (!ensureCapture(appCtx, front)) {
                false
            } else {
                mode = Mode.PREVIEW_ONLY
                publishStatus()
                true
            }
            if (ok) notifyState()
            onResult(ok)
        }
    }

    /**
     * Detiene la transmisión: manda "bye" a cada espectador y cierra sus
     * PeerConnection. Si la vista previa está abierta, la captura sigue
     * como vista previa local (apagar el video no debe cerrar el encuadre
     * que Bruney está mirando); si no, la cámara se apaga del todo.
     * [onDone] se invoca al terminar (hilo de video); ahí anuncia el
     * servicio el "video off", para que el orden on/off nunca se invierta
     * aunque el interruptor se mueva rápido.
     */
    fun stopStreaming(onDone: () -> Unit = {}) {
        post {
            if (mode == Mode.STREAMING) {
                closeAllPeers(sendBye = true)
                if (previewRenderer != null) {
                    mode = Mode.PREVIEW_ONLY
                    publishStatus()
                } else {
                    releaseCapture()
                    mode = Mode.OFF
                    BridgeState.videoStatus = null
                }
                BridgeState.videoViewers = 0
                BridgeState.videoActive = mode != Mode.OFF
                notifyState()
            }
            onDone()
        }
    }

    /** Apaga la captura local al cerrar la vista previa (solo preview). */
    fun stopPreviewOnly() {
        post {
            if (mode != Mode.PREVIEW_ONLY) return@post
            releaseCapture()
            mode = Mode.OFF
            BridgeState.videoStatus = null
            BridgeState.videoActive = false
            notifyState()
        }
    }

    /**
     * Crea EglBase/factory/fuente/capturador/pista y arranca la cámara.
     * Solo en el hilo de video. Cualquier fallo deja el motivo en
     * BridgeState.videoStatus y libera lo creado a medias: nunca crashea.
     */
    private fun ensureCapture(context: Context, front: Boolean): Boolean {
        if (localTrack != null) return true
        // Una sola captura en el proceso: si Instagram Live tiene la
        // cámara, el video WebRTC espera a que se detenga ese envío.
        if (!CameraOwner.acquire(CameraOwner.Owner.WEBRTC)) {
            setError(
                "La cámara está en uso por Instagram Live: " +
                    "detén ese envío primero"
            )
            return false
        }
        val ctx = context.applicationContext
        appContext = ctx
        frontCamera = front
        BridgeState.videoFrontCamera = front
        try {
            if (!Camera2Enumerator.isSupported(ctx)) {
                setError("Este celular no soporta Camera2: no hay video")
                releaseCapture()
                return false
            }
            if (!factoryInitialized) {
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(ctx)
                        .createInitializationOptions()
                )
                factoryInitialized = true
            }
            val egl = EglBase.create()
            eglBase = egl
            val pcFactory = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(H264PreferredEncoderFactory(egl))
                .setVideoDecoderFactory(
                    DefaultVideoDecoderFactory(egl.eglBaseContext)
                )
                .createPeerConnectionFactory()
            factory = pcFactory

            val enumerator = Camera2Enumerator(ctx)
            val deviceNames = enumerator.deviceNames.toList()
            val deviceName = deviceNames.firstOrNull {
                if (front) enumerator.isFrontFacing(it)
                else enumerator.isBackFacing(it)
            } ?: deviceNames.firstOrNull()
            if (deviceName == null) {
                setError("Sin cámara disponible en este celular")
                releaseCapture()
                return false
            }
            // La cámara real puede no ser la pedida si solo hay una.
            frontCamera = enumerator.isFrontFacing(deviceName)
            BridgeState.videoFrontCamera = frontCamera

            val source = pcFactory.createVideoSource(false)
            videoSource = source
            // Tope de salida de la fuente: si la cámara entrega un formato
            // mayor que el pedido, la fuente escala/descarta antes de que
            // los frames lleguen a codificadores y vista previa
            // (backpressure: nunca se acumulan frames sin consumir).
            source.adaptOutputFormat(CAPTURE_WIDTH, CAPTURE_HEIGHT, CAPTURE_FPS)
            val helper = SurfaceTextureHelper.create(
                "WristWaveCapture", egl.eglBaseContext
            )
            surfaceTextureHelper = helper
            val cam = enumerator.createCapturer(deviceName, cameraEventsHandler)
            if (cam == null) {
                setError("No se pudo abrir la cámara")
                releaseCapture()
                return false
            }
            capturer = cam
            cam.initialize(helper, ctx, source.capturerObserver)
            cam.startCapture(CAPTURE_WIDTH, CAPTURE_HEIGHT, CAPTURE_FPS)

            val track = pcFactory.createVideoTrack(VIDEO_TRACK_ID, source)
            track.setEnabled(true)
            localTrack = track
            BridgeState.videoActive = true
            Log.i(TAG, "Captura de video arrancada (frontal=$frontCamera)")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo arrancar la captura de video", e)
            setError("Error al abrir la cámara: ${e.message ?: "desconocido"}")
            releaseCapture()
            return false
        }
    }

    /**
     * Libera peers, capturador, pista, fuente, factory y EGL. Solo en el
     * hilo de video: stopCapture()/dispose() pueden bloquear, y bloquear
     * aquí no congela la UI.
     */
    private fun releaseCapture() {
        closeAllPeers(sendBye = false)
        // La vista previa no puede sobrevivir a la captura: se desadjunta y
        // se libera el renderer antes de soltar el contexto EGL. La
        // actividad tolera que su detach posterior sea un no-op.
        previewRenderer?.let { renderer ->
            try {
                localTrack?.removeSink(renderer)
            } catch (_: Exception) {
            }
            try {
                renderer.release()
            } catch (_: Exception) {
            }
        }
        previewRenderer = null
        try {
            capturer?.stopCapture()
        } catch (e: Exception) {
            Log.w(TAG, "stopCapture falló", e)
        }
        try {
            capturer?.dispose()
        } catch (_: Exception) {
        }
        capturer = null
        try {
            localTrack?.dispose()
        } catch (_: Exception) {
        }
        localTrack = null
        try {
            videoSource?.dispose()
        } catch (_: Exception) {
        }
        videoSource = null
        try {
            surfaceTextureHelper?.dispose()
        } catch (_: Exception) {
        }
        surfaceTextureHelper = null
        try {
            factory?.dispose()
        } catch (_: Exception) {
        }
        factory = null
        try {
            eglBase?.release()
        } catch (_: Exception) {
        }
        eglBase = null
        // Soltar la cámara para que Instagram Live pueda tomarla: sin
        // esto el dueño quedaba WEBRTC para siempre tras apagar el video.
        CameraOwner.release(CameraOwner.Owner.WEBRTC)
        BridgeState.videoViewers = 0
        BridgeState.videoActive = false
    }

    // -------------------------------------------------------- Vista previa

    /**
     * Adjunta el renderer de la vista previa a la pista local. Inicializa
     * el SurfaceViewRenderer con el contexto EGL de la captura (hay que
     * liberarlo con [detachPreview] al cerrar). La frontal se espeja como
     * cualquier selfie; lo que ve el espectador NO va espejado.
     * [onResult] recibe false si no hay captura activa.
     */
    fun attachPreview(
        renderer: SurfaceViewRenderer,
        onResult: (Boolean) -> Unit
    ) {
        post {
            val track = localTrack
            val egl = eglBase
            if (track == null || egl == null) {
                onResult(false)
                return@post
            }
            if (previewRenderer === renderer) {
                onResult(true)
                return@post
            }
            previewRenderer?.let { old ->
                try {
                    track.removeSink(old)
                } catch (_: Exception) {
                }
                try {
                    old.release()
                } catch (_: Exception) {
                }
            }
            try {
                renderer.init(egl.eglBaseContext, null)
                renderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
                renderer.setEnableHardwareScaler(true)
                renderer.setMirror(frontCamera)
                track.addSink(renderer)
                previewRenderer = renderer
                onResult(true)
            } catch (e: Exception) {
                Log.e(TAG, "No se pudo adjuntar la vista previa", e)
                previewRenderer = null
                onResult(false)
            }
        }
    }

    /** Desadjunta y libera el renderer; tolera llamadas repetidas. */
    fun detachPreview(renderer: SurfaceViewRenderer) {
        post {
            if (previewRenderer !== renderer) return@post
            previewRenderer = null
            try {
                localTrack?.removeSink(renderer)
            } catch (_: Exception) {
            }
            try {
                renderer.release()
            } catch (_: Exception) {
            }
        }
    }

    // ------------------------------------------------------------ Cámara

    /**
     * Alterna frontal/trasera. Sin captura solo cambia la preferencia
     * guardada para el próximo arranque; con captura usa switchCamera del
     * capturador y persiste el resultado cuando la cámara confirma.
     */
    fun switchCamera(context: Context) {
        val appCtx = context.applicationContext
        post {
            val cam = capturer
            if (cam == null) {
                frontCamera = !frontCamera
                BridgeState.videoFrontCamera = frontCamera
                persistFrontCamera(appCtx)
                notifyState()
                return@post
            }
            try {
                cam.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
                    override fun onCameraSwitchDone(isFrontCamera: Boolean) {
                        post {
                            frontCamera = isFrontCamera
                            BridgeState.videoFrontCamera = isFrontCamera
                            previewRenderer?.setMirror(isFrontCamera)
                            publishStatus()
                            appContext?.let { persistFrontCamera(it) }
                            notifyState()
                        }
                    }

                    override fun onCameraSwitchError(errorDescription: String) {
                        Log.w(TAG, "switchCamera falló: $errorDescription")
                        post {
                            BridgeState.videoStatus =
                                "No se pudo cambiar de cámara: $errorDescription"
                            notifyState()
                        }
                    }
                })
            } catch (e: Exception) {
                Log.w(TAG, "switchCamera lanzó excepción", e)
                BridgeState.videoStatus =
                    "No se pudo cambiar de cámara: ${e.message ?: "error"}"
                notifyState()
            }
        }
    }

    private fun persistFrontCamera(context: Context) {
        context.applicationContext
            .getSharedPreferences(BridgeService.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(BridgeService.KEY_VIDEO_FRONT, frontCamera)
            .apply()
    }

    private val cameraEventsHandler =
        object : CameraVideoCapturer.CameraEventsHandler {
            override fun onCameraError(errorDescription: String) {
                Log.e(TAG, "Error de cámara: $errorDescription")
                post {
                    BridgeState.videoStatus = "Error de cámara: $errorDescription"
                    notifyState()
                }
            }

            override fun onCameraDisconnected() {
                Log.w(TAG, "Cámara desconectada")
                post {
                    BridgeState.videoStatus =
                        "Cámara desconectada (¿otra app la está usando?)"
                    notifyState()
                }
            }

            override fun onCameraFreezed(errorDescription: String) {
                Log.w(TAG, "Cámara congelada: $errorDescription")
                post {
                    BridgeState.videoStatus = "Cámara congelada: $errorDescription"
                    notifyState()
                }
            }

            override fun onCameraOpening(cameraName: String) {
                Log.i(TAG, "Abriendo cámara $cameraName")
            }

            override fun onFirstFrameAvailable() {
                post {
                    publishStatus()
                    notifyState()
                }
            }

            override fun onCameraClosed() {
                Log.i(TAG, "Cámara cerrada")
            }
        }

    // --------------------------------------------------------- Señalización

    /**
     * Mensaje {"type":"webrtc","from":"viewer",…} recibido por el
     * WebSocket (hilo de OkHttp). Se reencola al hilo de video. Fuera de
     * transmisión se ignora todo: la vista previa local jamás acepta
     * espectadores.
     */
    fun handleSignaling(json: JSONObject) {
        if (mode != Mode.STREAMING) return
        val viewerId = json.optString("viewerId")
        if (viewerId.isEmpty()) return
        // Copiar lo necesario: el JSONObject no se comparte entre hilos.
        val kind = json.optString("kind")
        val sdp = json.optString("sdp")
        val candidate = json.optJSONObject("candidate")?.toString()
        post {
            if (mode != Mode.STREAMING) return@post
            when (kind) {
                "hello" -> onViewerHello(viewerId)
                "answer" -> onViewerAnswer(viewerId, sdp)
                "ice" -> onViewerIce(
                    viewerId,
                    candidate?.let { JSONObject(it) }
                )
                "bye" -> closePeer(viewerId, sendBye = false)
                else -> Log.w(TAG, "kind de señalización desconocido: $kind")
            }
        }
    }

    /** Solo en el hilo de video. */
    private fun onViewerHello(viewerId: String) {
        if (mode != Mode.STREAMING) return
        val pcFactory = factory ?: return
        val track = localTrack ?: return
        // Un hello nuevo del mismo espectador reemplaza su conexión.
        closePeer(viewerId, sendBye = false)
        if (peers.size >= MAX_VIEWERS) {
            // Cada espectador es un codificador más: sin tope, pestañas
            // olvidadas del dashboard saturan CPU/calor hasta colgar la
            // app. Al que sobra se le dice bye y puede reintentar luego.
            Log.w(TAG, "Máximo de espectadores ($MAX_VIEWERS): se rechaza $viewerId")
            sendBye(viewerId)
            return
        }
        val config = PeerConnection.RTCConfiguration(
            listOf(
                PeerConnection.IceServer.builder(STUN_URL).createIceServer()
            )
        ).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }
        val pc = pcFactory.createPeerConnection(config, peerObserver(viewerId))
        if (pc == null) {
            Log.e(TAG, "createPeerConnection devolvió null para $viewerId")
            return
        }
        peers[viewerId] = pc
        publishStatus()
        val sender = pc.addTrack(track, listOf(STREAM_ID))
        // Solo enviamos video: sendonly, sin recibir nada del espectador.
        // Es el único transceiver (una sola pista), no hace falta buscarlo.
        pc.transceivers.firstOrNull()
            ?.setDirection(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY)
        applyBitrateCap(sender)
        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription) {
                pc.setLocalDescription(object : SdpObserver {
                    override fun onCreateSuccess(d: SessionDescription) {}
                    override fun onSetSuccess() {
                        applyBitrateCap(sender)
                        sendSignal(
                            JSONObject()
                                .put("type", "webrtc")
                                .put("from", "bridge")
                                .put("to", "viewer")
                                .put("viewerId", viewerId)
                                .put("kind", "offer")
                                .put("sdp", description.description)
                        )
                    }

                    override fun onCreateFailure(error: String) {}
                    override fun onSetFailure(error: String) {
                        Log.e(TAG, "setLocalDescription(offer) falló: $error")
                    }
                }, description)
            }

            override fun onSetSuccess() {}
            override fun onCreateFailure(error: String) {
                Log.e(TAG, "createOffer falló para $viewerId: $error")
            }

            override fun onSetFailure(error: String) {}
        }, MediaConstraints())
        notifyState()
    }

    private fun onViewerAnswer(viewerId: String, sdp: String) {
        if (sdp.isEmpty()) return
        val pc = peers[viewerId] ?: return
        pc.setRemoteDescription(object : SdpObserver {
            override fun onCreateSuccess(d: SessionDescription) {}
            override fun onSetSuccess() {
                // Tras negociar ya existe el encoding: reafirmar el tope.
                pc.senders.firstOrNull()?.let { applyBitrateCap(it) }
            }

            override fun onCreateFailure(error: String) {}
            override fun onSetFailure(error: String) {
                Log.e(TAG, "setRemoteDescription(answer) falló: $error")
            }
        }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
    }

    private fun onViewerIce(viewerId: String, candidate: JSONObject?) {
        if (candidate == null) return
        val sdp = candidate.optString("candidate")
        if (sdp.isEmpty()) return // fin de candidatos: nada que añadir
        val pc = peers[viewerId] ?: return
        val ice = IceCandidate(
            candidate.optString("sdpMid"),
            candidate.optInt("sdpMLineIndex", 0),
            sdp
        )
        if (!pc.addIceCandidate(ice)) {
            Log.w(TAG, "addIceCandidate rechazó un candidato de $viewerId")
        }
    }

    private fun peerObserver(viewerId: String) = object : PeerConnection.Observer {
        override fun onIceCandidate(candidate: IceCandidate) {
            sendSignal(
                JSONObject()
                    .put("type", "webrtc")
                    .put("from", "bridge")
                    .put("to", "viewer")
                    .put("viewerId", viewerId)
                    .put("kind", "ice")
                    .put(
                        "candidate", JSONObject()
                            .put("candidate", candidate.sdp)
                            .put("sdpMid", candidate.sdpMid)
                            .put("sdpMLineIndex", candidate.sdpMLineIndex)
                    )
            )
        }

        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
            Log.i(TAG, "ICE $viewerId -> $state")
            when (state) {
                PeerConnection.IceConnectionState.CONNECTED,
                PeerConnection.IceConnectionState.COMPLETED -> post {
                    cancelDisconnectTimer(viewerId)
                }
                PeerConnection.IceConnectionState.DISCONNECTED -> post {
                    // Típico al cerrar la pestaña del dashboard o perder
                    // red: sin esto el peer (y su codificador) quedaba
                    // vivo para siempre y los zombis se acumulaban hasta
                    // saturar el celular. Gracia corta por si es un bache
                    // de red y se reconecta solo; si no, se cierra.
                    scheduleDisconnectClose(viewerId)
                }
                PeerConnection.IceConnectionState.FAILED,
                PeerConnection.IceConnectionState.CLOSED -> post {
                    // Sin TURN esto pasa en NAT simétrico: se cierra ese
                    // peer y el espectador puede reintentar con otro hello.
                    closePeer(viewerId, sendBye = false)
                }
                else -> Unit
            }
        }

        override fun onSignalingChange(state: PeerConnection.SignalingState) {}
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {}
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
        override fun onAddStream(stream: MediaStream) {}
        override fun onRemoveStream(stream: MediaStream) {}
        override fun onDataChannel(channel: DataChannel) {}
        override fun onRenegotiationNeeded() {}
    }

    /** Solo en el hilo de video. */
    private fun scheduleDisconnectClose(viewerId: String) {
        if (disconnectTimers.containsKey(viewerId)) return
        if (!peers.containsKey(viewerId)) return
        disconnectTimers[viewerId] = executor.schedule(
            {
                try {
                    disconnectTimers.remove(viewerId)
                    Log.w(
                        TAG,
                        "Espectador $viewerId desconectado " +
                            "${DISCONNECT_GRACE_MS / 1000}s: se cierra su peer"
                    )
                    closePeer(viewerId, sendBye = false)
                } catch (e: Exception) {
                    Log.e(TAG, "Fallo cerrando peer desconectado", e)
                }
            },
            DISCONNECT_GRACE_MS,
            TimeUnit.MILLISECONDS
        )
    }

    /** Solo en el hilo de video. */
    private fun cancelDisconnectTimer(viewerId: String) {
        disconnectTimers.remove(viewerId)?.cancel(false)
    }

    /**
     * Cierra el peer de un espectador (bye suyo, fallo ICE, desconexión
     * prolongada o reemplazo). Solo en el hilo de video; el dispose que
     * puede bloquear ya no toca la UI.
     */
    private fun closePeer(viewerId: String, sendBye: Boolean) {
        cancelDisconnectTimer(viewerId)
        val pc = peers.remove(viewerId) ?: return
        publishStatus()
        if (sendBye) sendBye(viewerId)
        try {
            pc.close()
        } catch (_: Exception) {
        }
        try {
            pc.dispose()
        } catch (_: Exception) {
        }
        notifyState()
    }

    /** Solo en el hilo de video. */
    private fun closeAllPeers(sendBye: Boolean) {
        val current = peers.toMap()
        peers.clear()
        disconnectTimers.values.forEach { it.cancel(false) }
        disconnectTimers.clear()
        for ((viewerId, pc) in current) {
            if (sendBye) sendBye(viewerId)
            try {
                pc.close()
            } catch (_: Exception) {
            }
            try {
                pc.dispose()
            } catch (_: Exception) {
            }
        }
        BridgeState.videoViewers = 0
    }

    private fun sendBye(viewerId: String) {
        sendSignal(
            JSONObject()
                .put("type", "webrtc")
                .put("from", "bridge")
                .put("to", "viewer")
                .put("viewerId", viewerId)
                .put("kind", "bye")
        )
    }

    private fun sendSignal(json: JSONObject) {
        val sender = signalSender
        if (sender == null) {
            Log.w(TAG, "Señalización sin WebSocket: se descarta ${json.optString("kind")}")
            return
        }
        sender(json)
    }

    /** Tope de bitrate por espectador vía parámetros del RtpSender. */
    private fun applyBitrateCap(sender: RtpSender) {
        try {
            val params = sender.parameters
            if (params.encodings.isEmpty()) return
            params.encodings.forEach {
                it.maxBitrateBps = MAX_BITRATE_BPS
                it.maxFramerate = CAPTURE_FPS
            }
            // Si el codificador no da abasto (celular caliente, cámara
            // trasera con mucho detalle), que baje resolución antes que
            // acumular frames y saturar la app.
            params.degradationPreference =
                org.webrtc.RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
            if (!sender.setParameters(params)) {
                Log.w(TAG, "setParameters rechazó el tope de bitrate")
            }
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo aplicar el tope de bitrate", e)
        }
    }

    /**
     * Fábrica de codificadores que solo ofrece H.264 cuando hay
     * codificador de hardware. Motivo (cuelgue v1.2, cámara trasera
     * ~1 min): la oferta por defecto pone VP8 primero y Chrome lo acepta,
     * así que el celular codificaba por SOFTWARE (libvpx) a 720x1280@30
     * por cada espectador; con la trasera (más resolución real, detalle y
     * ruido) la CPU se saturaba, subía el calor y la app dejaba de
     * responder. H.264 en Android casi siempre va por hardware
     * (MediaCodec) y Chrome/dashboard lo reproducen sin problema. Si el
     * celular no anuncia H.264, se deja la lista completa como respaldo.
     */
    private class H264PreferredEncoderFactory(egl: EglBase) :
        VideoEncoderFactory {
        private val delegate = DefaultVideoEncoderFactory(
            egl.eglBaseContext, true, true
        )

        override fun createEncoder(info: VideoCodecInfo): VideoEncoder? =
            delegate.createEncoder(info)

        override fun getSupportedCodecs(): Array<VideoCodecInfo> {
            val all = delegate.supportedCodecs
            val h264 = all.filter {
                it.name.equals("H264", ignoreCase = true)
            }
            if (h264.isEmpty()) {
                Log.w(TAG, "Sin codificador H.264: se ofrece todo")
                return all
            }
            Log.i(TAG, "Codificadores ofrecidos: solo H.264 (hardware)")
            return h264.toTypedArray()
        }
    }

    // --------------------------------------------------------------- Estado

    /** Solo en el hilo de video: texto de estado + conteo para la UI. */
    private fun publishStatus() {
        BridgeState.videoViewers = peers.size
        BridgeState.videoActive = mode != Mode.OFF
        val camera = if (frontCamera) "frontal" else "trasera"
        BridgeState.videoStatus = when (mode) {
            Mode.STREAMING -> {
                val n = peers.size
                val viewers = if (n == 1) "1 espectador" else "$n espectadores"
                "Transmitiendo video ($camera) · $viewers"
            }
            Mode.PREVIEW_ONLY ->
                "Vista previa local ($camera) · no se transmite nada"
            Mode.OFF -> BridgeState.videoStatus
        }
    }

    private fun setError(message: String) {
        BridgeState.videoStatus = message
        BridgeState.videoActive = false
    }

    private fun notifyState() {
        BridgeState.notifyChanged()
        onStateChanged?.invoke()
    }

    private const val TAG = "VideoStreamer"
    private const val STUN_URL = "stun:stun.l.google.com:19302"
    private const val VIDEO_TRACK_ID = "wristwave-video"
    private const val STREAM_ID = "wristwave-stream"

    // 540x960@24 (antes 720x1280@30): en el panel del Live se ve igual de
    // bien y el codificador + vista previa dejan de saturar CPU/GPU tras
    // minutos, que era parte del cuelgue.
    private const val CAPTURE_WIDTH = 540
    private const val CAPTURE_HEIGHT = 960
    private const val CAPTURE_FPS = 24
    private const val MAX_BITRATE_BPS = 1_200_000

    /** Dashboard + /live + uno extra; más codificadores = más calor. */
    private const val MAX_VIEWERS = 3

    /** Gracia antes de cerrar un peer en DISCONNECTED. */
    private const val DISCONNECT_GRACE_MS = 10_000L
}
