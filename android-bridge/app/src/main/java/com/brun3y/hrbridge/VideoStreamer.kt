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
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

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
 * Captura Camera2 (org.webrtc) 720x1280@30 en vertical, frontal por defecto
 * conmutable a trasera, tope ~2 Mbps por espectador. Ojo: cada espectador
 * es un PeerConnection con su propio codificador, así que CPU/calor/datos
 * de subida escalan con el número de espectadores.
 *
 * Hilos: start/stop/switch/preview se llaman desde el hilo principal
 * (actividad/servicio); la señalización entra por el hilo de OkHttp y los
 * callbacks de PeerConnection por el hilo de señalización de WebRTC. El
 * mapa de peers va sincronizado y el estado visible se publica en
 * BridgeState (campos volátiles).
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

    private val lock = Any()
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

    // ------------------------------------------------------------ Arranque

    /**
     * Arranca la transmisión (o sube una vista previa local a transmisión
     * reutilizando la captura). El anuncio "video on" lo manda BridgeService
     * tras un true aquí. Devuelve false si la cámara no pudo arrancar; el
     * motivo queda en BridgeState.videoStatus.
     */
    fun startStreaming(context: Context, front: Boolean): Boolean {
        synchronized(lock) {
            if (mode == Mode.STREAMING) return true
            if (!ensureCaptureLocked(context, front)) return false
            mode = Mode.STREAMING
            publishStatusLocked()
        }
        notifyState()
        return true
    }

    /**
     * Captura local de encuadre sin transmitir: no anuncia y
     * [handleSignaling] ignora todo mientras no haya transmisión.
     */
    fun startPreviewOnly(context: Context, front: Boolean): Boolean {
        synchronized(lock) {
            if (mode != Mode.OFF) return true // ya captura (preview o live)
            if (!ensureCaptureLocked(context, front)) return false
            mode = Mode.PREVIEW_ONLY
            publishStatusLocked()
        }
        notifyState()
        return true
    }

    /**
     * Detiene la transmisión: manda "bye" a cada espectador y cierra sus
     * PeerConnection. El anuncio "video off" lo manda BridgeService ANTES
     * de llamar aquí. Si la vista previa está abierta, la captura sigue
     * como vista previa local (apagar el video no debe cerrar el encuadre
     * que Bruney está mirando); si no, la cámara se apaga del todo.
     */
    fun stopStreaming() {
        synchronized(lock) {
            if (mode != Mode.STREAMING) return
            closeAllPeersLocked(sendBye = true)
            if (previewRenderer != null) {
                mode = Mode.PREVIEW_ONLY
                publishStatusLocked()
            } else {
                releaseCaptureLocked()
                mode = Mode.OFF
                BridgeState.videoStatus = null
            }
            BridgeState.videoViewers = 0
            BridgeState.videoActive = false
        }
        notifyState()
    }

    /** Apaga la captura local al cerrar la vista previa (solo preview). */
    fun stopPreviewOnly() {
        synchronized(lock) {
            if (mode != Mode.PREVIEW_ONLY) return
            releaseCaptureLocked()
            mode = Mode.OFF
            BridgeState.videoStatus = null
            BridgeState.videoActive = false
        }
        notifyState()
    }

    /**
     * Crea EglBase/factory/fuente/capturador/pista y arranca la cámara.
     * Debe llamarse con [lock] tomado y mode == OFF (o reutiliza si ya hay
     * captura). Cualquier fallo deja el motivo en BridgeState.videoStatus y
     * libera lo creado a medias: nunca crashea.
     */
    private fun ensureCaptureLocked(context: Context, front: Boolean): Boolean {
        if (localTrack != null) return true
        val ctx = context.applicationContext
        appContext = ctx
        frontCamera = front
        BridgeState.videoFrontCamera = front
        try {
            if (!Camera2Enumerator.isSupported(ctx)) {
                setErrorLocked("Este celular no soporta Camera2: no hay video")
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
                .setVideoEncoderFactory(
                    DefaultVideoEncoderFactory(egl.eglBaseContext, true, true)
                )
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
                setErrorLocked("Sin cámara disponible en este celular")
                releaseCaptureLocked()
                return false
            }
            // La cámara real puede no ser la pedida si solo hay una.
            frontCamera = enumerator.isFrontFacing(deviceName)
            BridgeState.videoFrontCamera = frontCamera

            val source = pcFactory.createVideoSource(false)
            videoSource = source
            val helper = SurfaceTextureHelper.create(
                "WristWaveCapture", egl.eglBaseContext
            )
            surfaceTextureHelper = helper
            val cam = enumerator.createCapturer(deviceName, cameraEventsHandler)
            if (cam == null) {
                setErrorLocked("No se pudo abrir la cámara")
                releaseCaptureLocked()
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
            setErrorLocked("Error al abrir la cámara: ${e.message ?: "desconocido"}")
            releaseCaptureLocked()
            return false
        }
    }

    /** Libera peers, capturador, pista, fuente, factory y EGL. Con [lock]. */
    private fun releaseCaptureLocked() {
        closeAllPeersLocked(sendBye = false)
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
        BridgeState.videoViewers = 0
        BridgeState.videoActive = false
    }

    // -------------------------------------------------------- Vista previa

    /**
     * Adjunta el renderer de la vista previa a la pista local. Inicializa
     * el SurfaceViewRenderer con el contexto EGL de la captura (hay que
     * liberarlo con [detachPreview] al cerrar). La frontal se espeja como
     * cualquier selfie; lo que ve el espectador NO va espejado.
     * Devuelve false si no hay captura activa.
     */
    fun attachPreview(renderer: SurfaceViewRenderer): Boolean {
        synchronized(lock) {
            val track = localTrack ?: return false
            val egl = eglBase ?: return false
            if (previewRenderer === renderer) return true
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
            renderer.init(egl.eglBaseContext, null)
            renderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
            renderer.setEnableHardwareScaler(true)
            renderer.setMirror(frontCamera)
            track.addSink(renderer)
            previewRenderer = renderer
            return true
        }
    }

    /** Desadjunta y libera el renderer; tolera llamadas repetidas. */
    fun detachPreview(renderer: SurfaceViewRenderer) {
        synchronized(lock) {
            if (previewRenderer !== renderer) return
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

    val isPreviewAttached: Boolean
        get() = synchronized(lock) { previewRenderer != null }

    // ------------------------------------------------------------ Cámara

    /**
     * Alterna frontal/trasera. Sin captura solo cambia la preferencia
     * guardada para el próximo arranque; con captura usa switchCamera del
     * capturador y persiste el resultado cuando la cámara confirma.
     */
    fun switchCamera(context: Context) {
        val cam: CameraVideoCapturer?
        synchronized(lock) {
            cam = capturer
            if (cam == null) {
                frontCamera = !frontCamera
                BridgeState.videoFrontCamera = frontCamera
                persistFrontCamera(context)
            }
        }
        if (cam == null) {
            notifyState()
            return
        }
        try {
            cam.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
                override fun onCameraSwitchDone(isFrontCamera: Boolean) {
                    synchronized(lock) {
                        frontCamera = isFrontCamera
                        BridgeState.videoFrontCamera = isFrontCamera
                        previewRenderer?.setMirror(isFrontCamera)
                        publishStatusLocked()
                    }
                    appContext?.let { persistFrontCamera(it) }
                    notifyState()
                }

                override fun onCameraSwitchError(errorDescription: String) {
                    Log.w(TAG, "switchCamera falló: $errorDescription")
                    synchronized(lock) {
                        BridgeState.videoStatus =
                            "No se pudo cambiar de cámara: $errorDescription"
                    }
                    notifyState()
                }
            })
        } catch (e: Exception) {
            Log.w(TAG, "switchCamera lanzó excepción", e)
            synchronized(lock) {
                BridgeState.videoStatus =
                    "No se pudo cambiar de cámara: ${e.message ?: "error"}"
            }
            notifyState()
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
                synchronized(lock) {
                    BridgeState.videoStatus = "Error de cámara: $errorDescription"
                }
                notifyState()
            }

            override fun onCameraDisconnected() {
                Log.w(TAG, "Cámara desconectada")
                synchronized(lock) {
                    BridgeState.videoStatus =
                        "Cámara desconectada (¿otra app la está usando?)"
                }
                notifyState()
            }

            override fun onCameraFreezed(errorDescription: String) {
                Log.w(TAG, "Cámara congelada: $errorDescription")
                synchronized(lock) {
                    BridgeState.videoStatus = "Cámara congelada: $errorDescription"
                }
                notifyState()
            }

            override fun onCameraOpening(cameraName: String) {
                Log.i(TAG, "Abriendo cámara $cameraName")
            }

            override fun onFirstFrameAvailable() {
                synchronized(lock) { publishStatusLocked() }
                notifyState()
            }

            override fun onCameraClosed() {
                Log.i(TAG, "Cámara cerrada")
            }
        }

    // --------------------------------------------------------- Señalización

    /**
     * Mensaje {"type":"webrtc","from":"viewer",…} recibido por el
     * WebSocket. Fuera de transmisión se ignora todo: la vista previa local
     * jamás acepta espectadores.
     */
    fun handleSignaling(json: JSONObject) {
        if (mode != Mode.STREAMING) return
        val viewerId = json.optString("viewerId")
        if (viewerId.isEmpty()) return
        when (json.optString("kind")) {
            "hello" -> onViewerHello(viewerId)
            "answer" -> onViewerAnswer(viewerId, json.optString("sdp"))
            "ice" -> onViewerIce(viewerId, json.optJSONObject("candidate"))
            "bye" -> closePeer(viewerId, sendBye = false)
            else -> Log.w(TAG, "kind de señalización desconocido: ${json.optString("kind")}")
        }
    }

    private fun onViewerHello(viewerId: String) {
        val pcFactory: PeerConnectionFactory
        val track: VideoTrack
        synchronized(lock) {
            if (mode != Mode.STREAMING) return
            val f = factory ?: return
            val t = localTrack ?: return
            pcFactory = f
            track = t
            // Un hello nuevo del mismo espectador reemplaza su conexión.
            peers.remove(viewerId)?.let { old ->
                try {
                    old.close()
                } catch (_: Exception) {
                }
                try {
                    old.dispose()
                } catch (_: Exception) {
                }
            }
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
        synchronized(lock) {
            if (mode != Mode.STREAMING) {
                pc.close()
                pc.dispose()
                return
            }
            peers[viewerId] = pc
            publishStatusLocked()
        }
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
        val pc = synchronized(lock) { peers[viewerId] } ?: return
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
        val pc = synchronized(lock) { peers[viewerId] } ?: return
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
            if (state == PeerConnection.IceConnectionState.FAILED ||
                state == PeerConnection.IceConnectionState.CLOSED
            ) {
                // Sin TURN esto pasa en NAT simétrico: se cierra ese peer y
                // el espectador puede reintentar con otro hello.
                closePeer(viewerId, sendBye = false)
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

    /** Cierra el peer de un espectador (bye suyo, fallo ICE o reemplazo). */
    private fun closePeer(viewerId: String, sendBye: Boolean) {
        val pc: PeerConnection?
        synchronized(lock) {
            pc = peers.remove(viewerId)
            if (pc != null) publishStatusLocked()
        }
        if (pc == null) return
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

    /** Con [lock] tomado. */
    private fun closeAllPeersLocked(sendBye: Boolean) {
        val current = peers.toMap()
        peers.clear()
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

    /** Tope ~2 Mbps por espectador vía parámetros del RtpSender. */
    private fun applyBitrateCap(sender: RtpSender) {
        try {
            val params = sender.parameters
            if (params.encodings.isEmpty()) return
            params.encodings.forEach { it.maxBitrateBps = MAX_BITRATE_BPS }
            if (!sender.setParameters(params)) {
                Log.w(TAG, "setParameters rechazó el tope de bitrate")
            }
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo aplicar el tope de bitrate", e)
        }
    }

    // --------------------------------------------------------------- Estado

    /** Con [lock] tomado: texto de estado + conteo para la UI. */
    private fun publishStatusLocked() {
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

    private fun setErrorLocked(message: String) {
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
    private const val CAPTURE_WIDTH = 720
    private const val CAPTURE_HEIGHT = 1280
    private const val CAPTURE_FPS = 30
    private const val MAX_BITRATE_BPS = 2_000_000
}
