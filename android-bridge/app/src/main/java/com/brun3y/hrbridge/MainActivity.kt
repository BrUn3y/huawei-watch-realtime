package com.brun3y.hrbridge

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * UI: URL del servidor, Iniciar/Detener, BPM y zona en grande, estado,
 * métricas de la sesión calculadas del stream de BPM (ver Metrics.kt) y
 * ajustes personales que alimentan esas métricas. El trabajo vive en
 * BridgeService; esta actividad pide permisos, arranca/detiene el servicio,
 * guarda el perfil y refleja BridgeState (~1 vez/s, al ritmo de las
 * muestras).
 */
class MainActivity : AppCompatActivity() {

    private lateinit var etUrl: EditText
    private lateinit var btnToggle: Button
    private lateinit var tvBpm: TextView
    private lateinit var tvZone: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvSent: TextView
    private lateinit var etAge: EditText
    private lateinit var etWeight: EditText
    private lateinit var spSex: Spinner
    private lateinit var etRestHr: EditText
    private lateinit var etMaxHr: EditText

    private val metricValueViews = mutableListOf<TextView>()
    private var loadingSettings = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etUrl = findViewById(R.id.etUrl)
        btnToggle = findViewById(R.id.btnToggle)
        tvBpm = findViewById(R.id.tvBpm)
        tvZone = findViewById(R.id.tvZone)
        tvStatus = findViewById(R.id.tvStatus)
        tvSent = findViewById(R.id.tvSent)
        etAge = findViewById(R.id.etAge)
        etWeight = findViewById(R.id.etWeight)
        spSex = findViewById(R.id.spSex)
        etRestHr = findViewById(R.id.etRestHr)
        etMaxHr = findViewById(R.id.etMaxHr)

        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        etUrl.setText(prefs.getString(KEY_URL, ""))

        buildMetricRows()
        setupSettings()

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

        refresh()
    }

    override fun onResume() {
        super.onResume()
        BridgeState.listener = { runOnUiThread { refresh() } }
        refresh()
    }

    override fun onPause() {
        BridgeState.listener = null
        super.onPause()
    }

    // ------------------------------------------------------------- Métricas

    /** Filas etiqueta/valor; el orden debe coincidir con [metricValues]. */
    private fun buildMetricRows() {
        val container = findViewById<LinearLayout>(R.id.metricsContainer)
        val labels = listOf(
            "Duración", "% FC máxima", "% reserva cardíaca",
            "Promedio (bpm)", "Mínima (bpm)", "Máxima (bpm)",
            "TRIMP Edwards", "TRIMP Banister",
            "Calorías estimadas (kcal)", "kcal/min actual",
            "Deriva cardíaca", "Recuperación 60 s (HRR60)",
            "FC reposo de sesión (bpm)",
            "Tiempo Z1 suave", "Tiempo Z2 base", "Tiempo Z3 aeróbico",
            "Tiempo Z4 umbral", "Tiempo Z5 máximo"
        )
        for (label in labels) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 6, 0, 6)
            }
            row.addView(TextView(this).apply {
                text = label
                textSize = 15f
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                )
            })
            val value = TextView(this).apply {
                text = "—"
                textSize = 15f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            row.addView(value)
            container.addView(row)
            metricValueViews.add(value)
        }
    }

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
            int(m.restSessionBpm),
            fmtClock(m.zoneSeconds[0]),
            fmtClock(m.zoneSeconds[1]),
            fmtClock(m.zoneSeconds[2]),
            fmtClock(m.zoneSeconds[3]),
            fmtClock(m.zoneSeconds[4])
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

    private fun refresh() {
        btnToggle.setText(if (BridgeState.running) R.string.btn_stop else R.string.btn_start)
        tvBpm.text = BridgeState.bpm?.toString() ?: "--"
        tvStatus.text = BridgeState.status
        tvSent.text = getString(R.string.sent_format, BridgeState.sentCount)

        val m = BridgeState.metrics
        val zi = m?.zoneIndex
        if (zi != null && BridgeState.bpm != null) {
            tvZone.text = ZONE_NAMES[zi]
            tvZone.setTextColor(Color.parseColor(ZONE_COLORS[zi]))
            tvBpm.setTextColor(Color.parseColor(ZONE_COLORS[zi]))
        } else {
            tvZone.text = ""
        }
        val values = metricValues(m)
        metricValueViews.forEachIndexed { i, view -> view.text = values[i] }
    }

    // -------------------------------------------------------------- Ajustes

    private fun setupSettings() {
        spSex.adapter = ArrayAdapter.createFromResource(
            this, R.array.sex_options, android.R.layout.simple_spinner_item
        ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }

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

        // Mismos nombres/colores de zona que el dashboard.
        private val ZONE_NAMES = listOf(
            "Z1 · suave", "Z2 · base", "Z3 · aeróbico", "Z4 · umbral", "Z5 · máximo"
        )
        private val ZONE_COLORS = listOf(
            "#7d8aa0", "#3fa7ff", "#35d07f", "#ffb02e", "#ff4747"
        )
    }
}
