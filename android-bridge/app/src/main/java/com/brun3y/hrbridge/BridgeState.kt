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
        // metrics se conserva: al detener queda el resumen de la sesión.
        notifyChanged()
    }
}
