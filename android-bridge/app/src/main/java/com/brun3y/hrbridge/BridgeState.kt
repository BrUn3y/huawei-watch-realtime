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

    /** Lo invoca el servicio tras cada cambio; la UI decide el hilo. */
    @Volatile var listener: (() -> Unit)? = null

    fun notifyChanged() {
        listener?.invoke()
    }

    fun reset() {
        running = false
        bpm = null
        status = "Detenido"
        sentCount = 0
        notifyChanged()
    }
}
