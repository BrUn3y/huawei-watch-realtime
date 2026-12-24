package com.brun3y.hrbridge

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * UI mínima: URL del servidor, Iniciar/Detener, BPM en grande, estado y
 * contador de muestras. Todo el trabajo vive en BridgeService; esta
 * actividad solo pide permisos, arranca/detiene el servicio y refleja
 * BridgeState.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var etUrl: EditText
    private lateinit var btnToggle: Button
    private lateinit var tvBpm: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvSent: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etUrl = findViewById(R.id.etUrl)
        btnToggle = findViewById(R.id.btnToggle)
        tvBpm = findViewById(R.id.tvBpm)
        tvStatus = findViewById(R.id.tvStatus)
        tvSent = findViewById(R.id.tvSent)

        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        etUrl.setText(prefs.getString(KEY_URL, ""))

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

    private fun refresh() {
        btnToggle.setText(if (BridgeState.running) R.string.btn_stop else R.string.btn_start)
        tvBpm.text = BridgeState.bpm?.toString() ?: "--"
        tvStatus.text = BridgeState.status
        tvSent.text = getString(R.string.sent_format, BridgeState.sentCount)
    }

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
    }
}
