package com.brun3y.hrbridge

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import androidx.core.app.NotificationCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Puente reloj -> servidor en un servicio en primer plano (tipo
 * connectedDevice), para que siga trabajando con la pantalla apagada y el
 * celular en la bolsa mientras Bruney entrena.
 *
 * BLE: escanea filtrando por el servicio Heart Rate (0x180D), prefiere el
 * nombre "HUAWEI WATCH HR…" (así se anuncia el GT 6 Pro al activar
 * «Transmisiones de datos de frecuencia cardíaca»), se suscribe a las
 * notificaciones de 0x2A37 y parsea cada muestra.
 *
 * WebSocket: publica {"type":"hr","bpm":N,"ts":epoch_ms,"source":"watch"}
 * (con "rr":[ms,...] si el reloj los emitiera), el mismo protocolo que el
 * puente de Chrome y el simulador del repo.
 *
 * Ubicación + temperatura (opcional, apagado por defecto): si Bruney activa
 * el interruptor en la app, publica {"type":"location","lat":..,"lon":..,
 * "alt":m,"speed":m/s,"accuracy":m,"ts":..,"source":"phone"} desde el GPS
 * del celular y {"type":"env","tempC":..,"ts":..,"source":"phone"} desde el
 * sensor de temperatura ambiente si el celular tiene uno (la mayoría no).
 * Al desactivarlo manda {"type":"location","state":"off"} para que el
 * dashboard y /live oculten el mapa al instante.
 *
 * Video en vivo WebRTC (opcional, apagado por defecto): si Bruney activa
 * «Transmitir video», anuncia {"type":"video","state":"on","ts":…,
 * "source":"android-bridge"} por el mismo WebSocket (y lo reanuncia tras
 * cada reconexión) y VideoStreamer atiende la señalización de cada
 * espectador. Al apagar el interruptor o detener el servicio anuncia
 * "state":"off" antes de cerrar. Solo video, sin audio. La captura sigue
 * con la pantalla apagada mientras el interruptor esté activo y el
 * servicio vivo (tipo de FGS camera, ver startForegroundWithNotification).
 *
 * Ambos lados reconectan solos con backoff exponencial. No se usa WakeLock:
 * el servicio en primer plano basta para recibir callbacks BLE y mantener el
 * socket con la pantalla apagada.
 */
class BridgeService : Service() {

    private enum class BleState { SEARCHING, CONNECTING, CONNECTED, BT_OFF, ERROR }
    private enum class WsState { NO_URL, INVALID_URL, CONNECTING, OPEN, DOWN }

    private val handler = Handler(Looper.getMainLooper())

    // Métricas de sesión calculadas del stream de BPM (ver Metrics.kt).
    private val metrics = MetricsEngine(Profile.DEFAULT)
    private var appliedProfileVersion = -1

    @Volatile private var running = false
    private var serverUrl: String? = null
    @Volatile private var igCameraWanted = false

    // --- BLE ---
    private var bleState = BleState.SEARCHING
    private var gatt: BluetoothGatt? = null
    private var scanning = false
    private var fallbackDevice: BluetoothDevice? = null
    private var bleBackoffMs = INITIAL_BACKOFF_MS

    // --- WebSocket ---
    private val httpClient = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private var webSocket: WebSocket? = null
    private var wsState = WsState.NO_URL
    private var wsBackoffMs = INITIAL_BACKOFF_MS
    private var wsGeneration = 0

    // --- Ubicación + temperatura (opcional) ---
    private var shareLocation = false
    private var locationManager: LocationManager? = null
    private var sensorManager: SensorManager? = null
    private var lastLocationJson: JSONObject? = null
    private var lastEnvJson: JSONObject? = null
    private var lastLocationSentAt = 0L
    private var lastTempSentAt = 0L
    private var lastTempValue: Double? = null

    // --- Video WebRTC (opcional) ---
    private var shareVideo = false

    // Última notificación posteada: publishState llega con cada muestra
    // (~1/s) y repostear la notificación a ese ritmo es trabajo IPC
    // innecesario que, con video transmitiendo, suma a la saturación.
    @Volatile private var lastNotificationAt = 0L
    @Volatile private var lastNotificationText = ""

    private val btStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!running) return
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_ON -> {
                    Log.i(TAG, "Bluetooth encendido; reanudando escaneo")
                    bleBackoffMs = INITIAL_BACKOFF_MS
                    startScan()
                }
                BluetoothAdapter.STATE_OFF -> {
                    bleState = BleState.BT_OFF
                    scanning = false
                    closeGatt()
                    publishState()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        registerReceiver(
            btStateReceiver,
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        )
        hookVideoStreamer()
    }

    /**
     * VideoStreamer es un singleton de proceso (la actividad adjunta la
     * vista previa a su captura); el servicio le inyecta el envío de
     * señalización por este WebSocket y el refresco de la notificación.
     */
    private fun hookVideoStreamer() {
        VideoStreamer.signalSender = { json -> sendJson(json) }
        VideoStreamer.onStateChanged = { publishState() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopEverything()
            stopSelf()
            return START_NOT_STICKY
        }

        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        if (intent?.action == ACTION_STOP_IG) {
            // Detener envío de Instagram (desde la app o la notificación):
            // libera cámara/codificador; la sesión del reloj sigue.
            InstagramLiveStreamer.stop()
            igCameraWanted = false
            if (running) {
                startForegroundWithNotification()
                publishState()
            }
            return START_STICKY
        }

        if (intent?.action == ACTION_START_IG) {
            // El perfil viaja por ID y se descifra aquí: la URL/clave
            // nunca van en intents, logs ni notificaciones. Sin perfil
            // guardado, la actividad pasa credenciales de sesión por
            // BridgeState en memoria (igSessionProfile) y se limpian al usar.
            val profileId = intent.getStringExtra(EXTRA_IG_PROFILE_ID)
            val profile = if (profileId != null) {
                IgCredentialStore.list(this).firstOrNull { it.id == profileId }
            } else {
                BridgeState.igSessionProfile.also {
                    BridgeState.igSessionProfile = null
                }
            }
            if (profile == null) {
                BridgeState.igState = BridgeState.IgState.ERROR
                BridgeState.igStatus =
                    "No se encontró el perfil de Instagram elegido"
                publishState()
                return START_STICKY
            }
            // FGS con tipo camera antes de abrir la cámara (app en primer
            // plano al pulsar Enviar señal; luego sigue al cambiar a Chrome).
            // El toggle viaja explícito en el intent (estado del
            // switch al pulsar Enviar señal); prefs solo es respaldo.
            // Sin cámara, InstagramLiveStreamer nunca instancia
            // Camera2Source.
            val useCamera = if (intent.hasExtra(EXTRA_IG_USE_CAMERA)) {
                intent.getBooleanExtra(EXTRA_IG_USE_CAMERA, true)
            } else {
                prefs.getBoolean(KEY_IG_USE_CAMERA, true)
            }
            igCameraWanted = useCamera
            startForegroundWithNotification()
            val front = prefs.getBoolean(KEY_VIDEO_FRONT, true)
            InstagramLiveStreamer.onStateChanged = {
                // Si el envío falló o terminó, el FGS ya no necesita el
                // tipo camera por Instagram.
                if (!InstagramLiveStreamer.isActive) igCameraWanted = false
                publishState()
            }
            InstagramLiveStreamer.start(this, profile, front, useCamera)
            publishState()
            return START_STICKY
        }

        if (intent?.action == ACTION_SET_LOCATION) {
            // Interruptor de ubicación movido con el servicio vivo (o justo
            // antes de arrancar): guardar y aplicar al momento.
            shareLocation = intent.getBooleanExtra(EXTRA_SHARE_LOCATION, false)
            prefs.edit().putBoolean(KEY_SHARE_LOCATION, shareLocation).apply()
            BridgeState.shareLocation = shareLocation
            if (running) {
                if (!shareLocation) sendLocationOff()
                // Reafirmar el tipo de FGS (con/sin location) y aplicar.
                startForegroundWithNotification()
                applyLocationSharing()
                publishState()
            }
            return START_STICKY
        }

        if (intent?.action == ACTION_SET_VIDEO) {
            // Interruptor de video movido con el servicio vivo: guardar y
            // aplicar al momento, igual que el de ubicación.
            shareVideo = intent.getBooleanExtra(EXTRA_SHARE_VIDEO, false)
            prefs.edit().putBoolean(KEY_SHARE_VIDEO, shareVideo).apply()
            BridgeState.shareVideo = shareVideo
            if (running) {
                hookVideoStreamer()
                if (shareVideo) {
                    // Primero reafirmar el FGS con tipo camera (la app está
                    // en primer plano: el interruptor se acciona ahí) y
                    // después abrir la cámara.
                    startForegroundWithNotification()
                    startVideoStreaming()
                } else {
                    // El "video off" se anuncia al terminar de cerrar en
                    // el hilo de video (callback), para que nunca se cruce
                    // con un arranque aún encolado. El tipo FGS se reafirma
                    // ya: la cámara se está apagando.
                    VideoStreamer.stopStreaming {
                        sendVideoState(false)
                        publishState()
                    }
                    startForegroundWithNotification()
                }
                publishState()
            }
            return START_STICKY
        }
        val rawUrl = intent?.getStringExtra(EXTRA_URL)
            ?: prefs.getString(KEY_URL, null)
        if (rawUrl != null) {
            prefs.edit().putString(KEY_URL, rawUrl).apply()
        }
        val newUrl = rawUrl?.let { normalizeUrl(it) }

        shareLocation = prefs.getBoolean(KEY_SHARE_LOCATION, false)
        BridgeState.shareLocation = shareLocation
        shareVideo = prefs.getBoolean(KEY_SHARE_VIDEO, false)
        BridgeState.shareVideo = shareVideo
        hookVideoStreamer()
        startForegroundWithNotification()

        if (!running) {
            running = true
            BridgeState.running = true
            BridgeState.sentCount = 0
            // Sesión de métricas nueva desde que se pulsa Iniciar.
            val profile = ProfilePrefs.load(this)
            BridgeState.profile = profile
            appliedProfileVersion = BridgeState.profileVersion
            metrics.reset(profile)
            BridgeState.metrics = null
            serverUrl = newUrl
            startScan()
            connectWebSocket()
            applyLocationSharing()
            // La intención de video persistida solo se materializa ahora,
            // con el servicio corriendo (y permiso CAMERA, ver dentro).
            if (shareVideo) startVideoStreaming()
        } else {
            if (newUrl != serverUrl) {
                // URL editada con el servicio vivo: reconectar solo el socket.
                serverUrl = newUrl
                wsBackoffMs = INITIAL_BACKOFF_MS
                connectWebSocket()
            }
            // Intención encendida pero captura caída (p. ej. permiso recién
            // concedido): reintentar sin reiniciar la sesión.
            if (shareVideo && !VideoStreamer.isStreaming) startVideoStreaming()
        }
        publishState()
        return START_STICKY
    }

    override fun onDestroy() {
        stopEverything()
        try {
            unregisterReceiver(btStateReceiver)
        } catch (_: IllegalArgumentException) {
            // Ya estaba desregistrado.
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ------------------------------------------------------------------ BLE

    @SuppressLint("MissingPermission") // La actividad pide los permisos antes.
    private fun startScan() {
        if (!running || scanning || gatt != null) return
        val adapter = bluetoothAdapter()
        if (adapter == null || !adapter.isEnabled) {
            bleState = BleState.BT_OFF
            publishState()
            return
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            bleState = BleState.BT_OFF
            publishState()
            return
        }
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(HR_SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            scanner.startScan(listOf(filter), settings, scanCallback)
            scanning = true
            fallbackDevice = null
            bleState = BleState.SEARCHING
            publishState()
        } catch (e: SecurityException) {
            Log.e(TAG, "Sin permiso BLE para escanear", e)
            bleState = BleState.ERROR
            publishState()
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        if (!scanning) return
        scanning = false
        handler.removeCallbacks(fallbackRunnable)
        try {
            bluetoothAdapter()?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: SecurityException) {
            // Sin permiso: nada que detener.
        }
    }

    private val fallbackRunnable = Runnable {
        // Pasó la espera y no apareció un Huawei: conectar al primer
        // dispositivo 0x180D que se haya visto (p. ej. una banda de pecho).
        val device = fallbackDevice
        if (running && scanning && device != null) {
            Log.i(TAG, "Conectando a dispositivo HR genérico: ${device.address}")
            connectTo(device)
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!running || !scanning) return
            val name = result.scanRecord?.deviceName ?: safeDeviceName(result.device)
            if (name != null && name.startsWith(WATCH_NAME_PREFIX)) {
                Log.i(TAG, "Reloj encontrado: $name (${result.device.address})")
                connectTo(result.device)
            } else if (fallbackDevice == null) {
                fallbackDevice = result.device
                handler.postDelayed(fallbackRunnable, FALLBACK_WAIT_MS)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            Log.e(TAG, "Escaneo BLE falló: error $errorCode")
            scanning = false
            if (running && errorCode != SCAN_FAILED_ALREADY_STARTED) {
                scheduleRescan()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun safeDeviceName(device: BluetoothDevice): String? =
        try {
            device.name
        } catch (_: SecurityException) {
            null
        }

    @SuppressLint("MissingPermission")
    private fun connectTo(device: BluetoothDevice) {
        stopScan()
        bleState = BleState.CONNECTING
        publishState()
        try {
            gatt = device.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: SecurityException) {
            Log.e(TAG, "Sin permiso BLE para conectar", e)
            bleState = BleState.ERROR
            publishState()
            scheduleRescan()
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (gatt !== this@BridgeService.gatt) return
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    Log.i(TAG, "GATT conectado; descubriendo servicios")
                    try {
                        gatt.discoverServices()
                    } catch (_: SecurityException) {
                        handleDisconnect()
                    }
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    Log.i(TAG, "GATT desconectado (status=$status)")
                    handleDisconnect()
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (gatt !== this@BridgeService.gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(TAG, "Descubrimiento de servicios falló: $status")
                handleDisconnect()
                return
            }
            val characteristic = gatt.getService(HR_SERVICE_UUID)
                ?.getCharacteristic(HR_MEASUREMENT_UUID)
            if (characteristic == null) {
                Log.e(TAG, "El dispositivo no expone 0x180D/0x2A37")
                handleDisconnect()
                return
            }
            try {
                gatt.setCharacteristicNotification(characteristic, true)
                val cccd = characteristic.getDescriptor(CCCD_UUID)
                if (cccd != null) {
                    if (Build.VERSION.SDK_INT >= 33) {
                        gatt.writeDescriptor(
                            cccd,
                            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        gatt.writeDescriptor(cccd)
                    }
                }
                bleState = BleState.CONNECTED
                bleBackoffMs = INITIAL_BACKOFF_MS
                publishState()
            } catch (e: SecurityException) {
                Log.e(TAG, "Sin permiso BLE para suscribirse", e)
                handleDisconnect()
            }
        }

        // Android 13+: el valor viene como parámetro.
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid == HR_MEASUREMENT_UUID) onHrValue(value)
        }

        // Android 12 y anterior.
        @Deprecated("Reemplazado en API 33")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (characteristic.uuid == HR_MEASUREMENT_UUID) {
                @Suppress("DEPRECATION")
                characteristic.value?.let { onHrValue(it) }
            }
        }
    }

    private fun onHrValue(value: ByteArray) {
        val sample = HrParser.parse(value) ?: return
        BridgeState.bpm = sample.bpm
        BridgeState.lastSampleAt = System.currentTimeMillis()
        // Si Bruney editó su perfil con el servicio vivo, recalcular.
        if (BridgeState.profileVersion != appliedProfileVersion) {
            appliedProfileVersion = BridgeState.profileVersion
            metrics.setProfile(BridgeState.profile)
        }
        metrics.add(sample.bpm, System.currentTimeMillis())
        BridgeState.metrics = metrics.snapshot()
        sendSample(sample)
        publishState()
    }

    private fun handleDisconnect() {
        closeGatt()
        BridgeState.bpm = null
        if (running) {
            bleState = BleState.SEARCHING
            scheduleRescan()
        }
        publishState()
    }

    @SuppressLint("MissingPermission")
    private fun closeGatt() {
        val current = gatt
        gatt = null
        if (current != null) {
            try {
                current.disconnect()
            } catch (_: SecurityException) {
            }
            current.close()
        }
    }

    private fun scheduleRescan() {
        if (!running) return
        val delay = bleBackoffMs
        bleBackoffMs = (bleBackoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        Log.i(TAG, "Reescaneo BLE en ${delay}ms")
        handler.postDelayed({ if (running) startScan() }, delay)
    }

    private fun bluetoothAdapter(): BluetoothAdapter? {
        val manager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return manager?.adapter
    }

    // ------------------------------------------------------------ WebSocket

    private fun connectWebSocket() {
        wsGeneration++
        val generation = wsGeneration
        webSocket?.cancel()
        webSocket = null

        val url = serverUrl
        if (url == null) {
            wsState = WsState.NO_URL
            publishState()
            return
        }
        val request = try {
            Request.Builder().url(url).build()
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "URL de servidor inválida: $url", e)
            wsState = WsState.INVALID_URL
            publishState()
            return
        }

        wsState = WsState.CONNECTING
        publishState()
        webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (generation != wsGeneration) return
                Log.i(TAG, "WebSocket conectado a $url")
                wsState = WsState.OPEN
                wsBackoffMs = INITIAL_BACKOFF_MS
                // Reenviar última ubicación/entorno tras reconectar.
                if (shareLocation) {
                    lastLocationJson?.let { sendJson(it) }
                    lastEnvJson?.let { sendJson(it) }
                }
                // Reanunciar el video tras (re)conectar: el servidor y los
                // espectadores nuevos necesitan saber que sigue en vivo.
                if (VideoStreamer.isStreaming) sendVideoState(true)
                publishState()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (generation != wsGeneration) return
                // Solo nos interesa la señalización WebRTC de espectadores;
                // el resto del tráfico (hr/location de otros puentes) se
                // ignora. Nuestros propios mensajes llevan from="bridge".
                try {
                    val json = JSONObject(text)
                    if (json.optString("type") == "webrtc" &&
                        json.optString("from") == "viewer"
                    ) {
                        VideoStreamer.handleSignaling(json)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Mensaje WebSocket no parseable", e)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (generation != wsGeneration) return
                Log.w(TAG, "WebSocket falló: ${t.message}")
                scheduleWsReconnect()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (generation != wsGeneration) return
                Log.i(TAG, "WebSocket cerrado: $code $reason")
                scheduleWsReconnect()
            }
        })
    }

    private fun scheduleWsReconnect() {
        if (!running) return
        wsState = WsState.DOWN
        publishState()
        val delay = wsBackoffMs
        wsBackoffMs = (wsBackoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        Log.i(TAG, "Reconexión WebSocket en ${delay}ms")
        handler.postDelayed({
            if (running && wsState != WsState.OPEN) connectWebSocket()
        }, delay)
    }

    private fun sendSample(sample: HrParser.Sample) {
        val socket = webSocket ?: return
        if (wsState != WsState.OPEN) return
        val json = JSONObject()
            .put("type", "hr")
            .put("bpm", sample.bpm)
            .put("ts", System.currentTimeMillis())
            .put("source", "watch")
        if (sample.rrMs.isNotEmpty()) {
            json.put("rr", JSONArray(sample.rrMs))
        }
        if (socket.send(json.toString())) {
            BridgeState.sentCount++
        }
    }

    // ------------------------------------------ Ubicación + temperatura

    private fun hasLocationPermission(): Boolean =
        checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
        checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * Arranca o detiene GPS + sensor según el interruptor. Sin permiso no se
     * comparte nada aunque el interruptor esté encendido (la UI lo avisa).
     */
    @SuppressLint("MissingPermission") // Se verifica hasLocationPermission().
    private fun applyLocationSharing() {
        stopLocationUpdates()
        if (!running || !shareLocation) {
            if (!shareLocation) {
                BridgeState.locationStatus = null
                BridgeState.tempC = null
            }
            return
        }
        if (!hasLocationPermission()) {
            BridgeState.locationStatus =
                "Ubicación activada pero sin permiso: no se envía nada"
            Log.w(TAG, "Compartir ubicación sin permiso; no se comparte")
            return
        }
        BridgeState.locationStatus = getString(R.string.location_status_waiting)

        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        locationManager = lm
        if (lm != null) {
            // GPS para altitud/precisión; red como respaldo rápido.
            for (provider in listOf(
                LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER
            )) {
                try {
                    if (lm.isProviderEnabled(provider)) {
                        lm.requestLocationUpdates(
                            provider, LOCATION_INTERVAL_MS, LOCATION_MIN_DISTANCE_M,
                            locationListener, Looper.getMainLooper()
                        )
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Proveedor $provider no disponible", e)
                }
            }
            // Última posición conocida para que el mapa aparezca ya.
            try {
                val last = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                    ?: lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
                if (last != null) onLocation(last, force = true)
            } catch (_: SecurityException) {
            }
        }

        val sm = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        sensorManager = sm
        val tempSensor = sm?.getDefaultSensor(Sensor.TYPE_AMBIENT_TEMPERATURE)
        BridgeState.hasTempSensor = tempSensor != null
        if (sm != null && tempSensor != null) {
            sm.registerListener(tempListener, tempSensor, SensorManager.SENSOR_DELAY_NORMAL)
        } else {
            // La mayoría de celulares no trae este sensor: no se inventa.
            Log.i(TAG, "Sin sensor de temperatura ambiente en este celular")
        }
        BridgeState.notifyChanged()
        // Heartbeat: quieto en interiores, GPS/red dejan de entregar updates
        // y el dashboard oculta el mapa tras 30 s sin datos frescos. Reenviar
        // la última posición conocida cada 10 s mantiene el mapa vivo sin
        // inventar movimiento (mismas coordenadas, ts nuevo).
        handler.removeCallbacks(locationHeartbeat)
        handler.postDelayed(locationHeartbeat, LOCATION_HEARTBEAT_MS)
    }

    private val locationHeartbeat = object : Runnable {
        override fun run() {
            if (!running || !shareLocation) return
            lastLocationJson?.let { last ->
                val json = JSONObject(last.toString())
                    .put("ts", System.currentTimeMillis())
                lastLocationJson = json
                sendJson(json)
            }
            lastEnvJson?.let { sendJson(it) }
            handler.postDelayed(this, LOCATION_HEARTBEAT_MS)
        }
    }

    private fun stopLocationUpdates() {
        handler.removeCallbacks(locationHeartbeat)
        try {
            locationManager?.removeUpdates(locationListener)
        } catch (_: Exception) {
        }
        try {
            sensorManager?.unregisterListener(tempListener)
        } catch (_: Exception) {
        }
    }

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            onLocation(location, force = false)
        }

        @Deprecated("Requerido en API < 30")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    private fun onLocation(location: Location, force: Boolean) {
        if (!running || !shareLocation) return
        val now = System.currentTimeMillis()
        if (!force && now - lastLocationSentAt < 1000L) return
        lastLocationSentAt = now
        val json = JSONObject()
            .put("type", "location")
            .put("lat", location.latitude)
            .put("lon", location.longitude)
            .put("ts", now)
            .put("source", "phone")
        if (location.hasAltitude()) json.put("alt", location.altitude)
        if (location.hasSpeed()) json.put("speed", location.speed.toDouble())
        if (location.hasAccuracy()) json.put("accuracy", location.accuracy.toDouble())
        lastLocationJson = json
        sendJson(json)
        BridgeState.locationStatus = getString(
            R.string.location_status_format,
            String.format(
                java.util.Locale.US, "%.5f, %.5f",
                location.latitude, location.longitude
            ),
            if (location.hasAltitude()) {
                "${location.altitude.toInt()} m"
            } else "—",
            BridgeState.tempC?.let {
                String.format(java.util.Locale.US, "%.1f °C", it)
            } ?: if (BridgeState.hasTempSensor == false) {
                getString(R.string.temp_no_sensor)
            } else getString(R.string.temp_waiting)
        )
        BridgeState.notifyChanged()
    }

    private val tempListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (!running || !shareLocation) return
            val tempC = event.values.firstOrNull()?.toDouble() ?: return
            BridgeState.tempC = tempC
            val now = System.currentTimeMillis()
            val changed = lastTempValue == null ||
                kotlin.math.abs(tempC - (lastTempValue ?: tempC)) >= 0.1
            if (!changed && now - lastTempSentAt < 30_000L) return
            lastTempValue = tempC
            lastTempSentAt = now
            val json = JSONObject()
                .put("type", "env")
                .put("tempC", tempC)
                .put("ts", now)
                .put("source", "phone")
            lastEnvJson = json
            sendJson(json)
            BridgeState.notifyChanged()
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private fun sendJson(json: JSONObject): Boolean {
        val socket = webSocket ?: return false
        if (wsState != WsState.OPEN) return false
        return socket.send(json.toString())
    }

    /** Avisa que la ubicación se desactivó: el mapa se oculta al instante. */
    private fun sendLocationOff() {
        lastLocationJson = null
        lastEnvJson = null
        sendJson(
            JSONObject()
                .put("type", "location")
                .put("state", "off")
                .put("ts", System.currentTimeMillis())
        )
    }

    // ------------------------------------------------------ Video WebRTC

    private fun hasCameraPermission(): Boolean =
        checkSelfPermission(android.Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    /** Anuncio de video en vivo (protocolo compartido, no cambiar). */
    private fun sendVideoState(on: Boolean) {
        sendJson(
            JSONObject()
                .put("type", "video")
                .put("state", if (on) "on" else "off")
                .put("ts", System.currentTimeMillis())
                .put("source", "android-bridge")
        )
    }

    /**
     * Arranca la captura y anuncia el video. Sin permiso CAMERA no se
     * captura ni se anuncia nada, aunque el interruptor esté encendido
     * (la UI muestra el motivo); el puente de FC sigue funcionando igual.
     * Si el WebSocket aún no está abierto, el anuncio sale al conectar
     * (onOpen reanuncia si VideoStreamer está transmitiendo).
     */
    private fun startVideoStreaming() {
        if (!running || !shareVideo || VideoStreamer.isStreaming) return
        if (!hasCameraPermission()) {
            BridgeState.videoStatus =
                "Video activado pero sin permiso de cámara: no se transmite nada"
            Log.w(TAG, "Transmitir video sin permiso CAMERA; no se transmite")
            publishState()
            return
        }
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val front = prefs.getBoolean(KEY_VIDEO_FRONT, true)
        // Asíncrono en el hilo de video: abrir la cámara ya no bloquea el
        // hilo principal (parte del arreglo ANR v1.2.1). El anuncio sale
        // del callback, solo si la captura quedó transmitiendo.
        VideoStreamer.startStreaming(this, front) { ok ->
            if (ok) sendVideoState(true)
            // Si falló, VideoStreamer ya dejó el error en BridgeState.
            publishState()
        }
    }

    /** Acepta ws://, wss://, http(s):// o solo el host (asume wss://). */
    private fun normalizeUrl(raw: String): String? {
        val url = raw.trim()
        if (url.isEmpty()) return null
        return when {
            url.startsWith("ws://") || url.startsWith("wss://") -> url
            url.startsWith("https://") -> "wss://" + url.removePrefix("https://")
            url.startsWith("http://") -> "ws://" + url.removePrefix("http://")
            else -> "wss://$url"
        }
    }

    // --------------------------------------------------------- Estado y UI

    private fun statusText(): String = when (bleState) {
        BleState.BT_OFF -> "Bluetooth apagado"
        BleState.ERROR -> "Error de Bluetooth (revisa permisos)"
        BleState.SEARCHING -> "Buscando reloj…"
        BleState.CONNECTING -> "Conectando al reloj…"
        BleState.CONNECTED -> when (wsState) {
            WsState.OPEN -> "Transmitiendo"
            WsState.NO_URL -> "Reloj conectado · sin servidor (falta URL)"
            WsState.INVALID_URL -> "Reloj conectado · URL inválida"
            WsState.CONNECTING, WsState.DOWN ->
                "Reloj conectado · sin servidor (reintentando)"
        }
    }

    private fun publishState() {
        BridgeState.status = statusText()
        BridgeState.notifyChanged()
        if (!running) return
        // Notificación como máximo cada 5 s, o al instante si cambió el
        // texto de estado/espectadores (el BPM solo no la repostea).
        val now = System.currentTimeMillis()
        val text = "${statusText()}|${VideoStreamer.isStreaming}|" +
            "${BridgeState.videoViewers}|${BridgeState.igState}"
        if (text == lastNotificationText &&
            now - lastNotificationAt < NOTIFICATION_MIN_INTERVAL_MS
        ) {
            return
        }
        lastNotificationText = text
        lastNotificationAt = now
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(NOTIF_ID, buildNotification())
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java)
            ?.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val bpmText = BridgeState.bpm?.let { "$it bpm" } ?: "-- bpm"
        val videoText = if (VideoStreamer.isStreaming) {
            " · VIDEO en vivo (${BridgeState.videoViewers})"
        } else ""
        val igText = when (BridgeState.igState) {
            BridgeState.IgState.SENDING -> " · Instagram: enviando señal"
            BridgeState.IgState.CONNECTING -> " · Instagram: conectando"
            BridgeState.IgState.RECONNECTING -> " · Instagram: reconectando"
            else -> ""
        }
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_heart)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText("$bpmText · ${statusText()}$videoText$igText")
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (InstagramLiveStreamer.isActive) {
            val stopIg = PendingIntent.getService(
                this,
                1,
                Intent(this, BridgeService::class.java)
                    .setAction(ACTION_STOP_IG),
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                R.drawable.ic_heart,
                getString(R.string.ig_btn_stop_sending),
                stopIg
            )
        }
        return builder.build()
    }

    private fun startForegroundWithNotification() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            // El tipo location exige permiso de ubicación concedido; sin él
            // Android 14+ rechaza el arranque del FGS.
            if (shareLocation && hasLocationPermission()) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            }
            // Igual con camera (tipo desde API 30): solo mientras el
            // interruptor de video está activo y con permiso CAMERA. Ojo
            // Android 14+: un FGS tipo camera iniciado con la app en
            // segundo plano puede quedarse sin acceso a la cámara; aquí el
            // interruptor y el botón Iniciar se accionan con la app en
            // primer plano, y después el video sigue con pantalla apagada
            // mientras el servicio viva.
            if ((shareVideo || igCameraWanted ||
                    InstagramLiveStreamer.isActive) &&
                hasCameraPermission() &&
                Build.VERSION.SDK_INT >= 30
            ) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
            startForeground(NOTIF_ID, notification, types)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun stopEverything() {
        InstagramLiveStreamer.stop()
        igCameraWanted = false
        if (shareLocation) sendLocationOff()
        // Anunciar video off y cerrar espectadores en el hilo de video,
        // sin bloquear el principal. Los hooks no se anulan aquí: el
        // cierre encolado aún los necesita para mandar los "bye", y el
        // próximo arranque los reinyecta (sendJson sin socket no envía).
        // Si la vista previa local está abierta, la captura sigue solo
        // para encuadrar; no se transmite nada más.
        val wasStreaming = VideoStreamer.isStreaming
        VideoStreamer.stopStreaming {
            if (wasStreaming) sendVideoState(false)
        }
        running = false
        handler.removeCallbacksAndMessages(null)
        stopScan()
        stopLocationUpdates()
        closeGatt()
        wsGeneration++
        webSocket?.close(1000, "detenido por el usuario")
        webSocket = null
        wsState = WsState.NO_URL
        bleState = BleState.SEARCHING
        bleBackoffMs = INITIAL_BACKOFF_MS
        wsBackoffMs = INITIAL_BACKOFF_MS
        stopForeground(STOP_FOREGROUND_REMOVE)
        BridgeState.reset()
    }

    companion object {
        private const val TAG = "HrBridge"
        private const val CHANNEL_ID = "hr_bridge"
        private const val NOTIF_ID = 1
        private const val PREFS = "hr_bridge"
        private const val KEY_URL = "server_url"
        const val KEY_SHARE_LOCATION = "share_location"
        const val KEY_SHARE_VIDEO = "share_video"
        const val KEY_VIDEO_FRONT = "video_front_camera"
        const val KEY_IG_USE_CAMERA = "ig_use_camera"

        /** Nombre de preferencias compartido con VideoStreamer (= PREFS). */
        const val PREFS_NAME = "hr_bridge"

        const val ACTION_STOP = "com.brun3y.hrbridge.ACTION_STOP"
        const val ACTION_SET_LOCATION = "com.brun3y.hrbridge.ACTION_SET_LOCATION"
        const val ACTION_SET_VIDEO = "com.brun3y.hrbridge.ACTION_SET_VIDEO"
        const val ACTION_START_IG = "com.brun3y.hrbridge.ACTION_START_IG"
        const val ACTION_STOP_IG = "com.brun3y.hrbridge.ACTION_STOP_IG"
        const val EXTRA_IG_PROFILE_ID = "extra_ig_profile_id"
        const val EXTRA_IG_USE_CAMERA = "extra_ig_use_camera"
        const val EXTRA_URL = "extra_url"
        const val EXTRA_SHARE_LOCATION = "extra_share_location"
        const val EXTRA_SHARE_VIDEO = "extra_share_video"

        private const val LOCATION_INTERVAL_MS = 2_000L
        // 0 m: con distancia mínima, estando quieto no llegan updates y el
        // mapa desaparecía del dashboard en menos de un minuto.
        private const val LOCATION_MIN_DISTANCE_M = 0f
        private const val LOCATION_HEARTBEAT_MS = 10_000L
        private const val NOTIFICATION_MIN_INTERVAL_MS = 5_000L

        private const val WATCH_NAME_PREFIX = "HUAWEI WATCH HR"
        private const val FALLBACK_WAIT_MS = 4_000L
        private const val INITIAL_BACKOFF_MS = 1_000L
        private const val MAX_BACKOFF_MS = 30_000L
        private const val SCAN_FAILED_ALREADY_STARTED = 2

        private val HR_SERVICE_UUID: UUID =
            UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb")
        private val HR_MEASUREMENT_UUID: UUID =
            UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb")
        private val CCCD_UUID: UUID =
            UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
