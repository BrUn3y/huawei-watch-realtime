package com.brun3y.hrbridge

import android.Manifest
import android.animation.ArgbEvaluator
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.SurfaceView
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import org.webrtc.SurfaceViewRenderer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * UI estilo dashboard neón: BPM gigante que late con color de zona, gráfica
 * en vivo, tarjetas de métricas oscuras, barras de tiempo en zona y
 * secciones Conexión (URL/QR/Iniciar-Detener), Transmisión (ubicación +
 * video WebRTC, ambos apagados por defecto, con vista previa Live de
 * encuadre estilo /live) y ajustes personales plegados. El trabajo vive en
 * BridgeService; esta actividad pide permisos, arranca/detiene el servicio,
 * guarda el perfil y refleja BridgeState (~1 vez/s, al ritmo de las
 * muestras). El historial de la gráfica se acumula aquí desde el BPM
 * publicado, sin tocar el servicio ni el motor de métricas.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var etUrl: EditText
    private lateinit var btnToggle: Button
    private lateinit var bpmRow: LinearLayout
    private lateinit var ivHeart: ImageView
    private lateinit var tvBpm: TextView
    private lateinit var tvZone: TextView
    private lateinit var tvPctMax: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvSent: TextView
    private lateinit var hrChart: HrChartView
    private lateinit var etAge: EditText
    private lateinit var etWeight: EditText
    private lateinit var spSex: Spinner
    private lateinit var etRestHr: EditText
    private lateinit var etMaxHr: EditText
    private lateinit var swShareLocation: Switch
    private lateinit var tvLocationStatus: TextView
    private var syncingLocationSwitch = false
    private lateinit var swShareVideo: Switch
    private lateinit var tvVideoStatus: TextView
    private lateinit var btnSwitchCamera: Button
    private var syncingVideoSwitch = false
    // Instagram Live (solo vertical; en horizontal son null).
    private var spIgProfile: Spinner? = null
    private var etIgName: EditText? = null
    private var etIgUrl: EditText? = null
    private var etIgKey: EditText? = null
    private var swIgSave: Switch? = null
    private var swIgCamera: Switch? = null
    private var tvIgStatus: TextView? = null
    private var btnIgToggle: Button? = null
    private var igPreview: SurfaceView? = null
    private var igProfiles: List<IgCredentialStore.Profile> = emptyList()
    private var igSelectedId: String? = null
    private var syncingIgSpinner = false

    private lateinit var btnSettingsHeader: TextView
    private lateinit var settingsContent: LinearLayout
    private var settingsExpanded = false

    // Vista previa Live (overlay 9:16 estilo /live; mismos IDs en ambas
    // orientaciones, en horizontal como columna centrada).
    private lateinit var previewOverlay: FrameLayout
    private lateinit var previewRenderer: SurfaceViewRenderer
    private lateinit var tvPreviewBadge: TextView
    private lateinit var tvPreviewMode: TextView
    private lateinit var tvPreviewElapsed: TextView
    private lateinit var tvPreviewBpm: TextView
    private lateinit var tvPreviewZone: TextView
    private lateinit var tvPreviewPct: TextView
    private lateinit var previewChart: HrChartView
    private lateinit var btnPreviewSwitchCamera: Button
    private lateinit var pvDuration: TextView
    private lateinit var pvAvg: TextView
    private lateinit var pvMax: TextView
    private lateinit var pvKcal: TextView
    private var previewOpen = false
    // Apertura de vista previa en curso (la cámara arranca async en el
    // hilo de video): evita aperturas dobles y cierres que se crucen.
    private var previewOpening = false
    private var previewGeneration = 0

    // Coalescencia de refresh(): llega ~1 vez/s por muestra, pero también
    // por cada cambio de estado de video/ubicación; con video en vivo la
    // UI no necesita más de 2 refrescos/s.
    private var lastRefreshAt = 0L
    private var refreshScheduled = false
    private val zoneBarFractions = FloatArray(5) { -1f }

    // Solo existen en layout-land (modo horizontal estilo dashboard); en
    // vertical son null y todo su uso va protegido.
    private var gaugeView: GaugeView? = null
    private var tvTrend: TextView? = null
    private var tvElapsed: TextView? = null

    private val metricValueViews = mutableListOf<TextView>()
    private val zoneBarFills = mutableListOf<View>()
    private val zoneTimeViews = mutableListOf<TextView>()
    private var loadingSettings = false

    // Historial para la gráfica: vive en BridgeState para sobrevivir la
    // recreación al girar el celular sin vaciar la gráfica ni la sesión.
    private val history: MutableList<Pair<Long, Int>>
        get() = BridgeState.chartHistory
    private var lastHistoryTs = 0L
    private var prevRunning = false
    private var prevCount = 0

    // Color de zona vigente y su transición suave; latido del BPM.
    private var currentColor: Int = Color.parseColor(ZONE_COLORS[2])
    private var colorAnimator: ValueAnimator? = null
    private var beatAnimator: ObjectAnimator? = null
    private var beatingBpm: Int? = null

    // Escáner QR: el dashboard muestra la URL del servidor en un código y
    // aquí se lee para no teclear la IP a mano.
    private val qrLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result?.contents
        if (contents != null) applyScannedUrl(contents)
        // contents == null: el usuario canceló; no hay nada que avisar.
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etUrl = findViewById(R.id.etUrl)
        btnToggle = findViewById(R.id.btnToggle)
        bpmRow = findViewById(R.id.bpmRow)
        ivHeart = findViewById(R.id.ivHeart)
        tvBpm = findViewById(R.id.tvBpm)
        tvZone = findViewById(R.id.tvZone)
        tvPctMax = findViewById(R.id.tvPctMax)
        tvStatus = findViewById(R.id.tvStatus)
        tvSent = findViewById(R.id.tvSent)
        hrChart = findViewById(R.id.hrChart)
        etAge = findViewById(R.id.etAge)
        etWeight = findViewById(R.id.etWeight)
        spSex = findViewById(R.id.spSex)
        etRestHr = findViewById(R.id.etRestHr)
        etMaxHr = findViewById(R.id.etMaxHr)
        gaugeView = findViewById(R.id.gaugeView)
        tvTrend = findViewById(R.id.tvTrend)
        tvElapsed = findViewById(R.id.tvElapsed)
        swShareLocation = findViewById(R.id.swShareLocation)
        tvLocationStatus = findViewById(R.id.tvLocationStatus)
        swShareVideo = findViewById(R.id.swShareVideo)
        tvVideoStatus = findViewById(R.id.tvVideoStatus)
        btnSwitchCamera = findViewById(R.id.btnSwitchCamera)
        spIgProfile = findViewById(R.id.spIgProfile)
        etIgName = findViewById(R.id.etIgName)
        etIgUrl = findViewById(R.id.etIgUrl)
        etIgKey = findViewById(R.id.etIgKey)
        swIgSave = findViewById(R.id.swIgSave)
        swIgCamera = findViewById(R.id.swIgCamera)
        tvIgStatus = findViewById(R.id.tvIgStatus)
        btnIgToggle = findViewById(R.id.btnIgToggle)
        igPreview = findViewById(R.id.igPreview)
        btnSettingsHeader = findViewById(R.id.btnSettingsHeader)
        settingsContent = findViewById(R.id.settingsContent)
        previewOverlay = findViewById(R.id.previewOverlay)
        previewRenderer = findViewById(R.id.previewRenderer)
        tvPreviewBadge = findViewById(R.id.tvPreviewBadge)
        tvPreviewMode = findViewById(R.id.tvPreviewMode)
        tvPreviewElapsed = findViewById(R.id.tvPreviewElapsed)
        tvPreviewBpm = findViewById(R.id.tvPreviewBpm)
        tvPreviewZone = findViewById(R.id.tvPreviewZone)
        tvPreviewPct = findViewById(R.id.tvPreviewPct)
        previewChart = findViewById(R.id.previewChart)
        btnPreviewSwitchCamera = findViewById(R.id.btnPreviewSwitchCamera)
        pvDuration = findViewById(R.id.pvDuration)
        pvAvg = findViewById(R.id.pvAvg)
        pvMax = findViewById(R.id.pvMax)
        pvKcal = findViewById(R.id.pvKcal)

        // Reenganche tras girar: si el puente ya corría, no tratarlo como
        // sesión nueva (eso vaciaría el historial compartido).
        prevRunning = BridgeState.running
        prevCount = BridgeState.metrics?.count ?: 0

        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        etUrl.setText(prefs.getString(KEY_URL, ""))

        BridgeState.videoFrontCamera =
            prefs.getBoolean(BridgeService.KEY_VIDEO_FRONT, true)

        buildMetricCards()
        buildZoneBars()
        setupSettings()
        setupLocationSwitch()
        setupVideoSwitch()
        setupInstagram()
        setupPreview()
        setupSettingsCollapse()
        applyZoneColor(currentColor)

        btnToggle.setOnClickListener {
            if (BridgeState.running) {
                stopService(Intent(this, BridgeService::class.java))
            } else {
                startBridgeIfPermitted()
            }
            refresh()
        }

        findViewById<Button>(R.id.btnBattery).setOnClickListener {
            requestBatteryExemption()
        }

        findViewById<Button>(R.id.btnScanQr).setOnClickListener {
            scanQrIfPermitted()
        }

        refresh()
    }

    override fun onResume() {
        super.onResume()
        BridgeState.listener = { runOnUiThread { requestRefresh() } }
        refresh()
    }

    override fun onPause() {
        // La vista previa se cierra al salir de la app o girar: si era solo
        // encuadre local, la cámara se apaga (privacidad); si se está
        // transmitiendo, el video sigue en el servicio sin la previa.
        if (previewOpen || previewOpening) closePreview()
        BridgeState.listener = null
        stopBeat()
        colorAnimator?.cancel()
        super.onPause()
    }

    override fun onDestroy() {
        if (previewOpen || previewOpening) closePreview()
        super.onDestroy()
    }

    // ------------------------------------------------------------- Métricas

    /**
     * Tarjetas de métricas en 2 columnas, estilo dashboard (etiqueta pequeña
     * en mayúsculas, valor grande). El orden debe coincidir con
     * [metricValues]. El tiempo en zona va aparte, en barras.
     */
    private fun buildMetricCards() {
        val container = findViewById<LinearLayout>(R.id.metricsContainer)
        if (resources.configuration.orientation ==
            Configuration.ORIENTATION_LANDSCAPE
        ) {
            buildMetricStrip(container)
            return
        }
        val labels = listOf(
            "Duración", "% FC máxima", "% reserva cardíaca",
            "Promedio (bpm)", "Mínima (bpm)", "Máxima (bpm)",
            "TRIMP Edwards", "TRIMP Banister",
            "Calorías estimadas (kcal)", "kcal/min actual",
            "Deriva cardíaca", "Recuperación 60 s (HRR60)",
            "FC reposo de sesión (bpm)"
        )
        val gap = dp(10)
        labels.chunked(2).forEach { pair ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = gap }
            }
            pair.forEachIndexed { index, label ->
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundResource(R.drawable.bg_card)
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                    layoutParams = LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                    ).apply { if (index == 0 && pair.size == 2) marginEnd = gap }
                }
                card.addView(TextView(this).apply {
                    text = label
                    setTextAppearance(R.style.MetricLabel)
                })
                val value = TextView(this).apply {
                    text = "—"
                    setTextAppearance(R.style.MetricValue)
                }
                card.addView(value)
                row.addView(card)
                metricValueViews.add(value)
            }
            if (pair.size == 1) {
                // Hueco para que la última tarjeta no se estire a todo el ancho.
                row.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                    ).apply { marginStart = gap }
                })
            }
            container.addView(row)
        }
    }

    /**
     * Franja compacta de métricas del modo horizontal, como la fila de
     * tarjetas del dashboard web: las 13 métricas en una sola fila de
     * celdas (valor grande, etiqueta corta debajo). El orden coincide con
     * [metricValues], igual que las tarjetas verticales.
     */
    private fun buildMetricStrip(container: LinearLayout) {
        val labels = listOf(
            "Duración", "% FC máx", "% reserva", "Promedio", "Mínima",
            "Máxima", "Edwards", "Banister", "kcal", "kcal/min", "Deriva",
            "HRR60", "Reposo"
        )
        labels.forEach { label ->
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(2), 0, dp(2), 0)
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                )
            }
            val value = TextView(this).apply {
                text = "—"
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                textSize = 14f
                setTextColor(
                    ContextCompat.getColor(this@MainActivity, R.color.text_primary)
                )
                typeface = android.graphics.Typeface.DEFAULT_BOLD
            }
            cell.addView(value)
            cell.addView(TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                letterSpacing = 0.05f
                textSize = 9f
                isAllCaps = true
                setTextColor(
                    ContextCompat.getColor(this@MainActivity, R.color.text_muted)
                )
            })
            container.addView(cell)
            metricValueViews.add(value)
        }
    }

    /** Barras de tiempo en zona Z1–Z5 con el color de cada zona. */
    private fun buildZoneBars() {
        val container = findViewById<LinearLayout>(R.id.zonesContainer)
        ZONE_NAMES.forEachIndexed { i, name ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { if (i > 0) topMargin = dp(10) }
            }
            row.addView(TextView(this).apply {
                text = name
                textSize = 12f
                setTextColor(Color.parseColor(ZONE_COLORS[i]))
                layoutParams = LinearLayout.LayoutParams(dp(96), LinearLayout.LayoutParams.WRAP_CONTENT)
            })
            // Pista oscura con relleno de color; el ancho lo manda el peso.
            val track = FrameLayout(this).apply {
                background = GradientDrawable().apply {
                    cornerRadius = dp(4).toFloat()
                    setColor(ContextCompat.getColor(this@MainActivity, R.color.panel_edge))
                }
                layoutParams = LinearLayout.LayoutParams(0, dp(8), 1f)
            }
            val fill = View(this).apply {
                background = GradientDrawable().apply {
                    cornerRadius = dp(4).toFloat()
                    setColor(Color.parseColor(ZONE_COLORS[i]))
                }
                layoutParams = FrameLayout.LayoutParams(0, FrameLayout.LayoutParams.MATCH_PARENT)
            }
            track.addView(fill)
            row.addView(track)
            val time = TextView(this).apply {
                text = "00:00"
                textSize = 12f
                gravity = Gravity.END
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_muted))
                layoutParams = LinearLayout.LayoutParams(dp(52), LinearLayout.LayoutParams.WRAP_CONTENT)
            }
            row.addView(time)
            container.addView(row)
            zoneBarFills.add(fill)
            zoneTimeViews.add(time)
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun metricValues(m: MetricsSnapshot?): List<String> {
        if (m == null || m.count == 0) return List(metricValueViews.size) { "—" }
        fun num(v: Double?, dec: Int = 0, suffix: String = ""): String =
            if (v == null) "—" else String.format(Locale.US, "%.${dec}f%s", v, suffix)
        fun int(v: Int?): String = v?.toString() ?: "—"
        val drift = m.driftPct?.let {
            String.format(Locale.US, "%+.1f%%", it)
        } ?: "—"
        val hrr = m.hrr60?.let {
            val hora = SimpleDateFormat("HH:mm", Locale.US).format(Date(it.atTs))
            "${it.value} bpm · $hora"
        } ?: "—"
        return listOf(
            fmtClock(m.durationSec),
            num(m.pctMax, 0, "%"),
            num(m.pctReserve, 0, "%"),
            num(m.avgBpm),
            int(m.minBpm),
            int(m.maxBpm),
            num(m.edwardsTrimp, 1),
            num(m.banisterTrimp, 1),
            num(m.kcalTotal),
            num(m.kcalPerMin, 1),
            drift,
            hrr,
            int(m.restSessionBpm)
        )
    }

    private fun fmtClock(sec: Double): String {
        val total = sec.roundToInt()
        val h = total / 3600
        val mm = (total % 3600) / 60
        val ss = total % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, mm, ss)
        else String.format(Locale.US, "%02d:%02d", mm, ss)
    }

    /**
     * Refresco coalescido: como máximo cada 500 ms. Las llamadas directas
     * a refresh() (toques del usuario) siguen siendo inmediatas.
     */
    private fun requestRefresh() {
        val now = System.currentTimeMillis()
        val elapsed = now - lastRefreshAt
        if (elapsed >= REFRESH_MIN_INTERVAL_MS) {
            refresh()
            return
        }
        if (refreshScheduled) return
        refreshScheduled = true
        window.decorView.postDelayed({
            refreshScheduled = false
            refresh()
        }, REFRESH_MIN_INTERVAL_MS - elapsed)
    }

    private fun refresh() {
        lastRefreshAt = System.currentTimeMillis()
        // Con la vista previa abierta, la pantalla principal queda tapada:
        // solo se actualiza la maqueta Live (y el historial que alimenta
        // su gráfica), no las 13 tarjetas ni las barras de zona.
        if (previewOpen) {
            val m = BridgeState.metrics
            val zi = m?.zoneIndex
            if (zi != null && BridgeState.bpm != null) {
                transitionZoneColor(Color.parseColor(ZONE_COLORS[zi]))
            }
            updateHistory(BridgeState.bpm, m)
            refreshVideoStatus()
            refreshPreview()
            return
        }
        btnToggle.setText(if (BridgeState.running) R.string.btn_stop else R.string.btn_start)
        val bpm = BridgeState.bpm
        tvBpm.text = bpm?.toString() ?: "--"
        tvStatus.text = BridgeState.status
        tvSent.text = getString(R.string.sent_format, BridgeState.sentCount)

        val m = BridgeState.metrics
        val zi = m?.zoneIndex
        if (zi != null && bpm != null) {
            tvZone.text = ZONE_NAMES[zi]
            transitionZoneColor(Color.parseColor(ZONE_COLORS[zi]))
        } else {
            tvZone.text = getString(R.string.zone_none)
        }
        tvPctMax.text = m?.pctMax?.let {
            getString(R.string.pct_max_format, it.roundToInt().toString())
        } ?: ""

        updateHistory(bpm, m)
        hrChart.setData(history, currentColor)
        updateBeat(bpm)

        // Solo horizontal (null en vertical): gauge, tendencia y sesión.
        gaugeView?.setData(m?.pctMax, currentColor)
        tvElapsed?.text = getString(
            R.string.elapsed_format, fmtClock(m?.durationSec ?: 0.0)
        )
        updateTrend(m)

        val values = metricValues(m)
        metricValueViews.forEachIndexed { i, view -> view.text = values[i] }
        updateZoneBars(m)
        refreshLocationStatus()
        refreshVideoStatus()
        refreshIgStatus()
        if (previewOpen) refreshPreview()
    }

    /** Acumula el BPM publicado para la gráfica; limpia al iniciar sesión. */
    private fun updateHistory(bpm: Int?, m: MetricsSnapshot?) {
        val count = m?.count ?: 0
        if ((BridgeState.running && !prevRunning) || count < prevCount) {
            history.clear()
            lastHistoryTs = 0L
        }
        prevRunning = BridgeState.running
        prevCount = count
        if (bpm == null || !BridgeState.running) return
        val now = System.currentTimeMillis()
        if (now - lastHistoryTs < 800L) return
        lastHistoryTs = now
        history.add(now to bpm)
        // Poda por lotes: removeAt(0) en cada muestra desplaza toda la
        // lista; solo se poda cuando sobran ~2 min de muestras.
        if (history.size > HISTORY_MAX_SAMPLES) {
            val cutoff = now - HrChartView.WINDOW_MS - 60_000L
            var drop = 0
            while (drop < history.size && history[drop].first < cutoff) drop++
            if (drop > 0) history.subList(0, drop).clear()
        }
    }

    /**
     * Tendencia vs hace 60 s, igual que el dashboard web: ▲ rojo si sube,
     * ▼ verde si baja. Solo horizontal; sin 65 s de sesión no se muestra.
     */
    private fun updateTrend(m: MetricsSnapshot?) {
        val view = tvTrend ?: return
        val last = history.lastOrNull()
        if (last == null || (m?.durationSec ?: 0.0) < 65.0) {
            view.text = ""
            return
        }
        val targetTs = last.first - 60_000L
        // Primera muestra de hace ~60 s; si hay un hueco grande (pantalla
        // apagada), la comparación no vale y se oculta.
        val past = history.firstOrNull { it.first >= targetTs }
        if (past == null || past.first > targetTs + 20_000L) {
            view.text = ""
            return
        }
        val delta = last.second - past.second
        view.text = when {
            delta > 0 -> "▲ +$delta bpm / min"
            delta < 0 -> "▼ $delta bpm / min"
            else -> "— 0 bpm / min"
        }
        view.setTextColor(
            Color.parseColor(
                when {
                    delta > 0 -> ZONE_COLORS[4]
                    delta < 0 -> ZONE_COLORS[2]
                    else -> "#8b96a5"
                }
            )
        )
    }

    private fun updateZoneBars(m: MetricsSnapshot?) {
        val seconds = m?.zoneSeconds ?: List(5) { 0.0 }
        val total = seconds.sum()
        seconds.forEachIndexed { i, sec ->
            zoneTimeViews[i].text = fmtClock(sec)
            val fraction = if (total > 0) (sec / total).toFloat() else 0f
            // Solo tocar el layout si el ancho cambió de verdad: post{} +
            // layoutParams cada segundo forzaba pasadas de layout con el
            // video transmitiendo.
            if (kotlin.math.abs(fraction - zoneBarFractions[i]) < 0.002f) {
                return@forEachIndexed
            }
            zoneBarFractions[i] = fraction
            val fill = zoneBarFills[i]
            fill.post {
                val trackWidth = (fill.parent as? View)?.width ?: 0
                val params = fill.layoutParams
                params.width = (trackWidth * fraction).toInt()
                fill.layoutParams = params
            }
        }
    }

    // ------------------------------------------- Color de zona y latido

    /** Tiñe BPM, corazón, píldora de zona y botón con el color de zona. */
    private fun applyZoneColor(color: Int) {
        currentColor = color
        tvBpm.setTextColor(color)
        tvBpm.setShadowLayer(dp(18).toFloat(), 0f, 0f, color)
        ivHeart.imageTintList = ColorStateList.valueOf(color)
        tvZone.backgroundTintList = ColorStateList.valueOf(color)
        btnToggle.backgroundTintList = ColorStateList.valueOf(color)
        gaugeView?.setColor(color)
        // La gráfica se tiñe en refresh() (~1/s), no en cada frame de la
        // animación de color: redibujar la curva 36 veces por transición
        // competía con la vista previa de video.
    }

    private fun transitionZoneColor(target: Int) {
        if (target == currentColor) return
        colorAnimator?.cancel()
        colorAnimator = ValueAnimator.ofObject(ArgbEvaluator(), currentColor, target).apply {
            duration = 600L
            addUpdateListener { applyZoneColor(it.animatedValue as Int) }
            start()
        }
    }

    /** Pulso de escala sincronizado al BPM; sin señal, sin latido. */
    private fun updateBeat(bpm: Int?) {
        if (bpm == null || bpm <= 0) {
            stopBeat()
            return
        }
        val current = beatingBpm
        if (current != null && kotlin.math.abs(current - bpm) < 3 &&
            beatAnimator?.isRunning == true
        ) {
            return
        }
        stopBeat()
        beatingBpm = bpm
        val beatMs = (60_000L / bpm).coerceIn(300L, 1500L)
        beatAnimator = ObjectAnimator.ofFloat(bpmRow, View.SCALE_X, 1f, 1.06f, 1f).apply {
            duration = beatMs
            repeatCount = ValueAnimator.INFINITE
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val scale = it.animatedValue as Float
                bpmRow.scaleY = scale
            }
            start()
        }
    }

    private fun stopBeat() {
        beatAnimator?.cancel()
        beatAnimator = null
        beatingBpm = null
        if (::bpmRow.isInitialized) {
            bpmRow.scaleX = 1f
            bpmRow.scaleY = 1f
        }
    }

    // -------------------------------------------------------------- Ajustes

    private fun setupSettings() {
        spSex.adapter = ArrayAdapter.createFromResource(
            this, R.array.sex_options, R.layout.spinner_item
        ).also { it.setDropDownViewResource(R.layout.spinner_dropdown) }

        loadingSettings = true
        val profile = ProfilePrefs.load(this)
        BridgeState.profile = profile
        etAge.setText(profile.ageYears?.toString() ?: "")
        etWeight.setText(profile.weightKg?.let { formatWeight(it) } ?: "")
        spSex.setSelection(if (profile.sex == 'M') 1 else 0)
        etRestHr.setText(profile.restHr?.toString() ?: "")
        etMaxHr.setText(profile.maxHr?.toString() ?: "")
        loadingSettings = false

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!loadingSettings) saveSettings()
            }
        }
        listOf(etAge, etWeight, etRestHr, etMaxHr).forEach {
            it.addTextChangedListener(watcher)
        }
        spSex.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?, view: View?, position: Int, id: Long
            ) {
                if (!loadingSettings) saveSettings()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun formatWeight(kg: Double): String =
        if (kg == kg.roundToInt().toDouble()) kg.roundToInt().toString()
        else kg.toString()

    private fun saveSettings() {
        val profile = Profile(
            ageYears = etAge.text.toString().trim().toIntOrNull(),
            weightKg = etWeight.text.toString().trim()
                .replace(',', '.').toDoubleOrNull(),
            sex = if (spSex.selectedItemPosition == 1) 'M' else 'H',
            restHr = etRestHr.text.toString().trim().toIntOrNull(),
            maxHr = etMaxHr.text.toString().trim().toIntOrNull()
        )
        ProfilePrefs.save(this, profile)
        BridgeState.profile = profile
        BridgeState.profileVersion++
    }

    // --------------------------------------- Compartir ubicación/temperatura

    /**
     * Interruptor de ubicación (apagado por defecto). Al encenderlo se pide
     * el permiso de ubicación si falta; si Bruney lo niega, el interruptor
     * vuelve a apagado y no se comparte nada. El estado se guarda y, si el
     * puente está corriendo, se aplica al momento (el mapa aparece o se
     * oculta sin reiniciar la sesión).
     */
    private fun setupLocationSwitch() {
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val enabled = prefs.getBoolean(BridgeService.KEY_SHARE_LOCATION, false)
        BridgeState.shareLocation = enabled
        syncingLocationSwitch = true
        swShareLocation.isChecked = enabled
        syncingLocationSwitch = false
        swShareLocation.setOnCheckedChangeListener { _, isChecked ->
            if (syncingLocationSwitch) return@setOnCheckedChangeListener
            if (isChecked && !hasLocationPermission()) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    ),
                    REQ_LOCATION
                )
                return@setOnCheckedChangeListener
            }
            applyShareLocation(isChecked)
        }
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED ||
        ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

    private fun applyShareLocation(enabled: Boolean) {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(BridgeService.KEY_SHARE_LOCATION, enabled).apply()
        BridgeState.shareLocation = enabled
        if (BridgeState.running) {
            val intent = Intent(this, BridgeService::class.java)
                .setAction(BridgeService.ACTION_SET_LOCATION)
                .putExtra(BridgeService.EXTRA_SHARE_LOCATION, enabled)
            ContextCompat.startForegroundService(this, intent)
        }
        refresh()
    }

    private fun refreshLocationStatus() {
        // BridgeState ya trae la intención vigente: no leer prefs en
        // cada refresco.
        val enabled = BridgeState.shareLocation
        if (swShareLocation.isChecked != enabled) {
            syncingLocationSwitch = true
            swShareLocation.isChecked = enabled
            syncingLocationSwitch = false
        }
        tvLocationStatus.text = when {
            !enabled -> getString(R.string.location_status_off)
            BridgeState.locationStatus != null -> BridgeState.locationStatus
            BridgeState.running -> getString(R.string.location_status_waiting)
            else -> "Ubicación activada: se compartirá al iniciar el puente"
        }
    }

    // ------------------------------------------------- Transmitir video

    /**
     * Interruptor de video (apagado por defecto), mismo patrón que el de
     * ubicación: al encenderlo se pide CAMERA si falta y si Bruney lo niega
     * el interruptor vuelve a apagado. La intención se persiste; la captura
     * solo arranca con el puente corriendo (si no corre, arranca al pulsar
     * Iniciar) y se puede encender/apagar sin reiniciar la sesión.
     */
    private fun setupVideoSwitch() {
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val enabled = prefs.getBoolean(BridgeService.KEY_SHARE_VIDEO, false)
        BridgeState.shareVideo = enabled
        syncingVideoSwitch = true
        swShareVideo.isChecked = enabled
        syncingVideoSwitch = false
        swShareVideo.setOnCheckedChangeListener { _, isChecked ->
            if (syncingVideoSwitch) return@setOnCheckedChangeListener
            if (isChecked && !hasCameraPermission()) {
                ActivityCompat.requestPermissions(
                    this, arrayOf(Manifest.permission.CAMERA), REQ_VIDEO_CAMERA
                )
                return@setOnCheckedChangeListener
            }
            applyShareVideo(isChecked)
        }
        btnSwitchCamera.setOnClickListener {
            VideoStreamer.switchCamera(this)
            refresh()
        }
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

    private fun applyShareVideo(enabled: Boolean) {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(BridgeService.KEY_SHARE_VIDEO, enabled).apply()
        BridgeState.shareVideo = enabled
        if (BridgeState.running) {
            val intent = Intent(this, BridgeService::class.java)
                .setAction(BridgeService.ACTION_SET_VIDEO)
                .putExtra(BridgeService.EXTRA_SHARE_VIDEO, enabled)
            ContextCompat.startForegroundService(this, intent)
        }
        refresh()
    }

    private fun refreshVideoStatus() {
        val enabled = BridgeState.shareVideo
        if (swShareVideo.isChecked != enabled) {
            syncingVideoSwitch = true
            swShareVideo.isChecked = enabled
            syncingVideoSwitch = false
        }
        tvVideoStatus.text = when {
            VideoStreamer.mode == VideoStreamer.Mode.PREVIEW_ONLY ->
                BridgeState.videoStatus ?: getString(R.string.preview_local_note)
            !enabled -> getString(R.string.video_status_off)
            !BridgeState.running -> getString(R.string.video_status_pending)
            else -> BridgeState.videoStatus
                ?: getString(R.string.video_status_starting)
        }
        val cameraLabel = getString(
            R.string.btn_camera_format,
            getString(
                if (BridgeState.videoFrontCamera) R.string.camera_front
                else R.string.camera_back
            )
        )
        btnSwitchCamera.text = cameraLabel
        btnPreviewSwitchCamera.text = cameraLabel
    }

    // ---------------------------------------------------- Instagram Live

    /**
     * Sección Instagram Live (solo vertical): perfiles guardados cifrados,
     * credenciales de sesión sin guardar, Enviar señal / Detener envío.
     * La clave se muestra enmascarada (campo password) y nunca se registra.
     */
    private fun setupInstagram() {
        val spinner = spIgProfile ?: return
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        swIgCamera?.isChecked =
            prefs.getBoolean(BridgeService.KEY_IG_USE_CAMERA, true)
        swIgCamera?.setOnCheckedChangeListener { _, checked ->
            // commit(): el estado debe estar guardado antes de Enviar.
            prefs.edit()
                .putBoolean(BridgeService.KEY_IG_USE_CAMERA, checked)
                .commit()
            // Un error viejo de cámara no debe seguir visible tras
            // cambiar el toggle (parecía que apagado seguía fallando).
            if (!InstagramLiveStreamer.isActive) {
                BridgeState.igStatus = null
                if (BridgeState.igState == BridgeState.IgState.ERROR ||
                    BridgeState.igState == BridgeState.IgState.AUTH_ERROR) {
                    BridgeState.igState = BridgeState.IgState.OFF
                }
            }
            refresh()
        }
        reloadIgProfiles(selectId = null)
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?, view: View?, position: Int, id: Long
            ) {
                if (syncingIgSpinner) return
                val profile = igProfiles.getOrNull(position - 1)
                igSelectedId = profile?.id
                if (profile != null) {
                    etIgName?.setText(profile.name)
                    etIgUrl?.setText(profile.url)
                    etIgKey?.setText(profile.key)
                    swIgSave?.isChecked = true
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        btnIgToggle?.setOnClickListener {
            if (InstagramLiveStreamer.isActive) {
                val intent = Intent(this, BridgeService::class.java)
                    .setAction(BridgeService.ACTION_STOP_IG)
                ContextCompat.startForegroundService(this, intent)
                igPreview?.let { InstagramLiveStreamer.detachPreview(it) }
                refresh()
            } else if (swIgCamera?.isChecked == true &&
                !hasCameraPermission()) {
                ActivityCompat.requestPermissions(
                    this, arrayOf(Manifest.permission.CAMERA), REQ_IG_CAMERA
                )
            } else {
                startInstagramSending()
            }
        }
        findViewById<Button>(R.id.btnIgSwitchCamera)?.setOnClickListener {
            InstagramLiveStreamer.switchCamera(this)
            refresh()
        }
        findViewById<Button>(R.id.btnIgDelete)?.setOnClickListener {
            val profile = igProfiles.firstOrNull { it.id == igSelectedId }
                ?: return@setOnClickListener
            IgCredentialStore.delete(this, profile.id)
            Toast.makeText(
                this,
                getString(R.string.ig_deleted_format, profile.name),
                Toast.LENGTH_SHORT
            ).show()
            etIgName?.setText("")
            etIgUrl?.setText("")
            etIgKey?.setText("")
            reloadIgProfiles(selectId = null)
            refresh()
        }
    }

    private fun reloadIgProfiles(selectId: String?) {
        val spinner = spIgProfile ?: return
        igProfiles = IgCredentialStore.list(this)
        val names = listOf(getString(R.string.ig_profile_none)) +
            igProfiles.map { it.name }
        syncingIgSpinner = true
        spinner.adapter = ArrayAdapter(
            this, R.layout.spinner_item, names
        ).apply {
            setDropDownViewResource(R.layout.spinner_dropdown)
        }
        val index = igProfiles.indexOfFirst { it.id == selectId }
        spinner.setSelection(if (index >= 0) index + 1 else 0)
        igSelectedId = if (index >= 0) selectId else null
        syncingIgSpinner = false
    }

    private fun startInstagramSending() {
        val url = IgCredentialStore.normalizeRtmpsUrl(
            etIgUrl?.text?.toString()?.trim().orEmpty()
        )
        if (url.isNotEmpty()) etIgUrl?.setText(url)
        val key = etIgKey?.text?.toString()?.trim().orEmpty()
        val save = swIgSave?.isChecked == true
        // Guardar PRIMERO el perfil editado (URL+clave juntos): si la
        // validación o el puente fallan después, la edición no se pierde
        // ni vuelve la URL vieja guardada.
        var savedProfile: IgCredentialStore.Profile? = null
        if (save && url.isNotEmpty() && key.isNotEmpty()) {
            val name = etIgName?.text?.toString()?.trim()
                ?.ifEmpty { "Cuenta principal" } ?: "Cuenta principal"
            savedProfile = IgCredentialStore.save(
                this,
                IgCredentialStore.Profile(
                    id = igSelectedId ?: "",
                    name = name,
                    url = url,
                    key = key
                )
            )
            reloadIgProfiles(selectId = savedProfile.id)
            // reloadIgProfiles puede repoblar campos desde el perfil;
            // reafirmar lo editado/normalizado.
            etIgUrl?.setText(url)
            etIgKey?.setText(key)
        }
        if (!BridgeState.running) {
            Toast.makeText(this, R.string.ig_need_bridge, Toast.LENGTH_LONG)
                .show()
            return
        }
        if (!IgCredentialStore.isValidRtmpsUrl(url)) {
            Toast.makeText(this, R.string.ig_invalid_url, Toast.LENGTH_LONG)
                .show()
            return
        }
        if (key.isEmpty()) {
            Toast.makeText(this, R.string.ig_missing_key, Toast.LENGTH_LONG)
                .show()
            return
        }
        // Limpiar el estado anterior: si algo falla antes de enviar,
        // no debe quedar visible el error del intento previo.
        BridgeState.igStatus = getString(R.string.ig_status_preparing)
        BridgeState.igState = BridgeState.IgState.CONNECTING
        val intent = Intent(this, BridgeService::class.java)
            .setAction(BridgeService.ACTION_START_IG)
            // Estado real del switch al pulsar, sin depender de prefs.
            .putExtra(
                BridgeService.EXTRA_IG_USE_CAMERA,
                swIgCamera?.isChecked == true
            )
        if (savedProfile != null) {
            Toast.makeText(
                this,
                getString(R.string.ig_saved_format, savedProfile.name),
                Toast.LENGTH_SHORT
            ).show()
            intent.putExtra(BridgeService.EXTRA_IG_PROFILE_ID, savedProfile.id)
        } else {
            // Sin guardar: solo memoria de sesión, desaparece al cerrar.
            BridgeState.igSessionProfile = IgCredentialStore.Profile(
                id = "", name = "Sesión", url = url, key = key
            )
        }
        ContextCompat.startForegroundService(this, intent)
        igPreview?.let { preview ->
            preview.visibility = View.VISIBLE
            InstagramLiveStreamer.attachPreview(preview)
        }
        refresh()
    }

    private fun refreshIgStatus() {
        val status = tvIgStatus ?: return
        status.text = BridgeState.igStatus
            ?: getString(R.string.ig_status_off)
        btnIgToggle?.setText(
            if (InstagramLiveStreamer.isActive) {
                R.string.ig_btn_stop_sending
            } else {
                R.string.ig_btn_send
            }
        )
        if (!InstagramLiveStreamer.isActive) {
            igPreview?.visibility = View.GONE
        }
    }

    // ---------------------------------------------------- Vista previa Live

    /**
     * Vista previa de encuadre con la maqueta de /live. Decisión de
     * privacidad: si el video está apagado, la previa enciende solo la
     * captura local (sin anunciar nada ni aceptar espectadores) y al
     * cerrarla la cámara se apaga; si ya se está transmitiendo, se adjunta
     * a la misma captura en vivo y cerrarla no detiene la transmisión.
     */
    private fun setupPreview() {
        findViewById<Button>(R.id.btnPreviewLive).setOnClickListener {
            openPreviewIfPermitted()
        }
        findViewById<Button>(R.id.btnPreviewClose).setOnClickListener {
            closePreview()
        }
        btnPreviewSwitchCamera.setOnClickListener {
            VideoStreamer.switchCamera(this)
            refresh()
        }
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (previewOpen) {
                        closePreview()
                    } else {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        )
    }

    private fun openPreviewIfPermitted() {
        if (!hasCameraPermission()) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.CAMERA), REQ_CAMERA_PREVIEW
            )
            return
        }
        openPreview()
    }

    private fun openPreview() {
        if (previewOpen || previewOpening) return
        previewOpening = true
        val generation = ++previewGeneration
        val front = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(BridgeService.KEY_VIDEO_FRONT, true)
        // La cámara arranca en el hilo de video (async): abrir la previa
        // ya no bloquea la UI aunque el HAL tarde. Si Bruney cierra o
        // gira mientras tanto, la generación invalida este resultado.
        VideoStreamer.startPreviewOnly(this, front) { started ->
            runOnUiThread {
                if (generation != previewGeneration) return@runOnUiThread
                if (!started) {
                    previewOpening = false
                    Toast.makeText(
                        this,
                        BridgeState.videoStatus ?: "No se pudo abrir la cámara",
                        Toast.LENGTH_LONG
                    ).show()
                    refresh()
                    return@runOnUiThread
                }
                VideoStreamer.attachPreview(previewRenderer) { attached ->
                    runOnUiThread {
                        if (generation != previewGeneration) {
                            return@runOnUiThread
                        }
                        previewOpening = false
                        if (!attached) {
                            Toast.makeText(
                                this, "No se pudo mostrar la cámara",
                                Toast.LENGTH_LONG
                            ).show()
                            VideoStreamer.stopPreviewOnly()
                            refresh()
                            return@runOnUiThread
                        }
                        previewOpen = true
                        previewOverlay.visibility = View.VISIBLE
                        stopBeat()
                        refresh()
                    }
                }
            }
        }
    }

    private fun closePreview() {
        previewGeneration++
        previewOpening = false
        if (!previewOpen) {
            // Apertura cancelada a mitad: si quedó captura local sin
            // previa, apagarla (si transmite, stopPreviewOnly no toca).
            VideoStreamer.detachPreview(previewRenderer)
            VideoStreamer.stopPreviewOnly()
            return
        }
        previewOpen = false
        // Liberar el renderer (init/release van en pareja) y, si era solo
        // encuadre local, apagar la cámara. Si se transmite, no se toca.
        VideoStreamer.detachPreview(previewRenderer)
        VideoStreamer.stopPreviewOnly()
        previewOverlay.visibility = View.GONE
        refresh()
    }

    /** Maqueta de /live con datos reales de BridgeState (o --/— sin señal). */
    private fun refreshPreview() {
        val bpm = BridgeState.bpm
        val m = BridgeState.metrics
        val streaming = VideoStreamer.isStreaming
        tvPreviewBadge.setText(
            if (streaming) R.string.preview_badge_live
            else R.string.preview_badge_local
        )
        tvPreviewBadge.backgroundTintList = ColorStateList.valueOf(
            Color.parseColor(if (streaming) ZONE_COLORS[4] else ZONE_COLORS[0])
        )
        tvPreviewMode.text = when {
            streaming -> getString(
                R.string.preview_live_note_format, BridgeState.videoViewers
            )
            VideoStreamer.mode == VideoStreamer.Mode.OFF ->
                BridgeState.videoStatus ?: getString(R.string.preview_local_note)
            else -> getString(R.string.preview_local_note)
        }
        tvPreviewElapsed.text = getString(
            R.string.elapsed_format, fmtClock(m?.durationSec ?: 0.0)
        )
        tvPreviewBpm.text = bpm?.toString() ?: "--"
        tvPreviewBpm.setTextColor(currentColor)
        tvPreviewBpm.setShadowLayer(dp(18).toFloat(), 0f, 0f, currentColor)
        val zi = m?.zoneIndex
        if (zi != null && bpm != null) {
            tvPreviewZone.text = ZONE_NAMES[zi]
            tvPreviewZone.backgroundTintList =
                ColorStateList.valueOf(Color.parseColor(ZONE_COLORS[zi]))
        } else {
            tvPreviewZone.text = getString(R.string.zone_none)
            tvPreviewZone.backgroundTintList =
                ColorStateList.valueOf(Color.parseColor(ZONE_COLORS[0]))
        }
        tvPreviewPct.text = m?.pctMax?.let {
            getString(R.string.pct_max_format, it.roundToInt().toString())
        } ?: ""
        previewChart.setData(history, currentColor)
        val values = metricValues(m)
        pvDuration.text = values[0]
        pvAvg.text = values[3]
        pvMax.text = values[5]
        pvKcal.text = values[8]
    }

    // -------------------------------------------------- Ajustes plegados

    /** Ajustes personales colapsables, cerrados por defecto. */
    private fun setupSettingsCollapse() {
        settingsContent.visibility =
            if (settingsExpanded) View.VISIBLE else View.GONE
        updateSettingsHeader()
        btnSettingsHeader.setOnClickListener {
            settingsExpanded = !settingsExpanded
            settingsContent.visibility =
                if (settingsExpanded) View.VISIBLE else View.GONE
            updateSettingsHeader()
        }
    }

    private fun updateSettingsHeader() {
        btnSettingsHeader.text =
            getString(R.string.settings_title) +
                if (settingsExpanded) "  ▾" else "  ▸"
    }

    // ---------------------------------------------------------- Escaneo QR

    private fun scanQrIfPermitted() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.CAMERA), REQ_CAMERA
            )
            return
        }
        launchQrScanner()
    }

    private fun launchQrScanner() {
        val options = ScanOptions()
            .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            .setPrompt(getString(R.string.qr_prompt))
            .setBeepEnabled(false)
            .setOrientationLocked(false)
        qrLauncher.launch(options)
    }

    /**
     * Aplica la URL leída del QR igual que si se hubiera tecleado: rellena
     * el campo y la guarda. Si el puente está corriendo, el servicio sigue
     * con la URL anterior hasta reiniciar, igual que al editarla a mano
     * (la URL solo se lee al arrancar el servicio).
     */
    private fun applyScannedUrl(contents: String) {
        val url = contents.trim()
        if (!isPlausibleServerUrl(url)) {
            Toast.makeText(this, R.string.qr_invalid, Toast.LENGTH_LONG).show()
            return
        }
        etUrl.setText(url)
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_URL, url).apply()
        val message = if (BridgeState.running) {
            getString(R.string.qr_saved_running_format, url)
        } else {
            getString(R.string.qr_saved_format, url)
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    /**
     * Misma aceptación que BridgeService.normalizeUrl (ws/wss/http/https o
     * solo el host), pero exigiendo que parezca un host de verdad para no
     * guardar cualquier texto que traiga un QR ajeno.
     */
    private fun isPlausibleServerUrl(raw: String): Boolean {
        if (raw.isEmpty() || raw.any { it.isWhitespace() }) return false
        val rest = when {
            raw.startsWith("ws://") -> raw.removePrefix("ws://")
            raw.startsWith("wss://") -> raw.removePrefix("wss://")
            raw.startsWith("https://") -> raw.removePrefix("https://")
            raw.startsWith("http://") -> raw.removePrefix("http://")
            raw.contains("://") -> return false
            else -> raw
        }
        val hostPort = rest.substringBefore('/').substringBefore('?')
        if (hostPort.isEmpty()) return false
        val host = hostPort.substringBefore(':')
        val port = hostPort.substringAfter(':', "")
        if (port.isNotEmpty() && port.toIntOrNull() !in 1..65535) return false
        if (host == "localhost") return true
        // IP o dominio: etiquetas alfanuméricas con guiones, al menos un punto.
        return host.contains('.') && host.split('.').all { label ->
            label.isNotEmpty() && label.all { it.isLetterOrDigit() || it == '-' }
        }
    }

    // ------------------------------------------------------ Arranque/permisos

    private fun startBridgeIfPermitted() {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQ_PERMISSIONS)
            return
        }
        startBridge()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_LOCATION) {
            if (hasLocationPermission()) {
                applyShareLocation(true)
            } else {
                syncingLocationSwitch = true
                swShareLocation.isChecked = false
                syncingLocationSwitch = false
                Toast.makeText(
                    this, R.string.location_no_permission, Toast.LENGTH_LONG
                ).show()
                refresh()
            }
            return
        }
        if (requestCode == REQ_VIDEO_CAMERA) {
            if (hasCameraPermission()) {
                applyShareVideo(true)
            } else {
                syncingVideoSwitch = true
                swShareVideo.isChecked = false
                syncingVideoSwitch = false
                Toast.makeText(
                    this, R.string.video_no_permission, Toast.LENGTH_LONG
                ).show()
                refresh()
            }
            return
        }
        if (requestCode == REQ_IG_CAMERA) {
            if (hasCameraPermission()) {
                startInstagramSending()
            } else {
                Toast.makeText(
                    this, R.string.ig_no_camera_permission, Toast.LENGTH_LONG
                ).show()
            }
            return
        }
        if (requestCode == REQ_CAMERA_PREVIEW) {
            if (hasCameraPermission()) {
                openPreview()
            } else {
                Toast.makeText(
                    this, R.string.preview_no_camera_permission, Toast.LENGTH_LONG
                ).show()
            }
            return
        }
        if (requestCode == REQ_CAMERA) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                launchQrScanner()
            } else {
                Toast.makeText(
                    this, R.string.qr_no_camera_permission, Toast.LENGTH_LONG
                ).show()
            }
            return
        }
        if (requestCode != REQ_PERMISSIONS) return
        // La notificación es opcional; los de Bluetooth/ubicación no.
        val bleGranted = blePermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
        if (bleGranted) {
            startBridge()
        } else {
            Toast.makeText(
                this,
                "Sin permiso de Bluetooth no se puede leer el reloj",
                Toast.LENGTH_LONG
            ).show()
        }
        refresh()
    }

    private fun startBridge() {
        val url = etUrl.text.toString().trim()
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_URL, url).apply()
        saveSettings()
        val intent = Intent(this, BridgeService::class.java)
            .putExtra(BridgeService.EXTRA_URL, url)
        ContextCompat.startForegroundService(this, intent)
    }

    /** Permisos imprescindibles para escanear/conectar BLE según la versión. */
    private fun blePermissions(): List<String> =
        if (Build.VERSION.SDK_INT >= 31) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            // Android 11 o anterior: escanear BLE exige ubicación precisa.
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun requiredPermissions(): List<String> {
        val perms = blePermissions().toMutableList()
        if (Build.VERSION.SDK_INT >= 33) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        // Si la intención de video está encendida pero el permiso de cámara
        // se revocó, pedirlo al iniciar; si se niega, el puente de FC
        // arranca igual y el video avisa en su línea de estado.
        val shareVideo = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(BridgeService.KEY_SHARE_VIDEO, false)
        if (shareVideo) perms.add(Manifest.permission.CAMERA)
        return perms
    }

    private fun requestBatteryExemption() {
        val power = getSystemService(PowerManager::class.java)
        if (power?.isIgnoringBatteryOptimizations(packageName) == true) {
            Toast.makeText(
                this,
                "La app ya puede ejecutarse en segundo plano",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        try {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            Toast.makeText(
                this,
                "Busca la app en Ajustes > Batería y permite su ejecución en segundo plano",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    companion object {
        private const val PREFS = "hr_bridge"
        private const val KEY_URL = "server_url"
        private const val REQ_PERMISSIONS = 1001
        private const val REQ_CAMERA = 1002
        private const val REQ_LOCATION = 1003
        private const val REQ_VIDEO_CAMERA = 1004
        private const val REQ_CAMERA_PREVIEW = 1005
        private const val REQ_IG_CAMERA = 1006
        private const val REFRESH_MIN_INTERVAL_MS = 500L
        // ~13 min a 1 muestra/s: ventana de gráfica (10 min) + margen.
        private const val HISTORY_MAX_SAMPLES = 800

        // Mismos nombres/colores de zona que el dashboard.
        private val ZONE_NAMES = listOf(
            "Z1 · suave", "Z2 · base", "Z3 · aeróbico", "Z4 · umbral", "Z5 · máximo"
        )
        private val ZONE_COLORS = listOf(
            "#7d8aa0", "#3fa7ff", "#35d07f", "#ffb02e", "#ff4747"
        )
    }
}
