package com.brun3y.hrbridge

import android.content.Context
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Métricas calculables desde el stream de BPM (~1 muestra/s): espejo del
 * MetricsEngine de public/dashboard.html, con las mismas fórmulas. Detalle y
 * límites en el README raíz, sección «Métricas calculadas».
 *
 * Perfil del usuario; un campo nulo o fuera de rango hace que las métricas
 * que lo necesitan devuelvan null (la UI muestra «—») en vez de inventar.
 */
data class Profile(
    val ageYears: Int?,
    val weightKg: Double?,
    val sex: Char?, // 'H' hombre, 'M' mujer
    val restHr: Int?,
    val maxHr: Int?
) {
    val validAge get() = ageYears != null && ageYears in 10..100
    val validWeight get() = weightKg != null && weightKg in 30.0..250.0
    val validSex get() = sex == 'H' || sex == 'M'
    val validRest get() = restHr != null && restHr in 30..120
    val validMax get() = maxHr != null && maxHr in 120..230
    val validReserve get() = validRest && validMax && maxHr!! > restHr!!

    /** Solo para zonas si falta la FCmáx; las métricas muestran «—». */
    val effectiveMaxHr get() = if (validMax) maxHr!! else 190

    companion object {
        val DEFAULT = Profile(ageYears = 35, weightKg = 75.0, sex = 'H',
            restHr = 60, maxHr = 190)
    }
}

/** Persistencia del perfil en el mismo SharedPreferences de la URL. */
object ProfilePrefs {
    private const val PREFS = "hr_bridge"
    private const val KEY_AGE = "profile_age"
    private const val KEY_WEIGHT = "profile_weight"
    private const val KEY_SEX = "profile_sex"
    private const val KEY_REST = "profile_rest_hr"
    private const val KEY_MAX = "profile_max_hr"

    fun load(context: Context): Profile {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.contains("profile_saved")) {
            return Profile.DEFAULT
        }
        fun intOrNull(key: String): Int? =
            prefs.getInt(key, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }
        val weight = prefs.getFloat(KEY_WEIGHT, Float.NaN)
        val sex = prefs.getString(KEY_SEX, null)?.firstOrNull()
        return Profile(
            ageYears = intOrNull(KEY_AGE),
            weightKg = if (weight.isNaN()) null else weight.toDouble(),
            sex = sex,
            restHr = intOrNull(KEY_REST),
            maxHr = intOrNull(KEY_MAX)
        )
    }

    fun save(context: Context, profile: Profile) {
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        fun putIntOrRemove(key: String, value: Int?) {
            if (value == null) editor.remove(key) else editor.putInt(key, value)
        }
        putIntOrRemove(KEY_AGE, profile.ageYears)
        if (profile.weightKg == null) editor.remove(KEY_WEIGHT)
        else editor.putFloat(KEY_WEIGHT, profile.weightKg.toFloat())
        if (profile.sex == null) editor.remove(KEY_SEX)
        else editor.putString(KEY_SEX, profile.sex.toString())
        putIntOrRemove(KEY_REST, profile.restHr)
        putIntOrRemove(KEY_MAX, profile.maxHr)
        // Marca de «perfil guardado» aunque algún campo quede vacío.
        editor.putBoolean("profile_saved", true)
        editor.apply()
    }
}

data class Hrr60(val value: Int, val atTs: Long, val peakBpm: Int)

data class MetricsSnapshot(
    val count: Int,
    val currentBpm: Int?,
    val durationSec: Double,
    val avgBpm: Double?,
    val minBpm: Int?,
    val maxBpm: Int?,
    val pctMax: Double?,
    val pctReserve: Double?,
    val zoneIndex: Int?,
    val zoneSeconds: List<Double>,
    val edwardsTrimp: Double?,
    val banisterTrimp: Double?,
    val kcalTotal: Double?,
    val kcalPerMin: Double?,
    val driftPct: Double?,
    val hrr60: Hrr60?,
    val restSessionBpm: Int?
)

/**
 * Motor de métricas de sesión. No es thread-safe: BridgeService lo alimenta
 * desde el callback BLE (un solo hilo de muestras a la vez en la práctica) y
 * publica snapshots inmutables en BridgeState.
 */
class MetricsEngine(profile: Profile) {

    private var prof: Profile = profile
    private val samples = mutableListOf<Pair<Int, Long>>() // bpm, ts epoch ms

    private var zoneSeconds = DoubleArray(5)
    private var edwards = 0.0
    private var banister = 0.0
    private var kcal = 0.0
    private var sumBpm = 0L
    private var minBpm: Int? = null
    private var maxBpm: Int? = null
    // Histograma de BPM (0..300) para el percentil 5 sin ordenar todas
    // las muestras en cada snapshot (~1/s, sesión larga = miles).
    private val bpmHistogram = IntArray(301)

    // Recuperación cardíaca (HRR60): pico sostenido -> caída >= 15 bpm.
    private var peakBpm: Int? = null
    private var peakTs: Long = 0
    private var holdStartTs: Long? = null
    private var holdSecSaved = 0.0
    private var measuringPeakBpm: Int? = null
    private var measuringPeakTs: Long = 0
    private var lastHrr: Hrr60? = null

    fun reset(profile: Profile) {
        prof = profile
        samples.clear()
        resetAccumulators()
    }

    /** Recalcula todo desde las muestras guardadas con el perfil nuevo. */
    fun setProfile(profile: Profile) {
        prof = profile
        val kept = samples.toList()
        samples.clear()
        resetAccumulators()
        kept.forEach { (bpm, ts) -> add(bpm, ts) }
    }

    private fun resetAccumulators() {
        zoneSeconds = DoubleArray(5)
        edwards = 0.0; banister = 0.0; kcal = 0.0
        sumBpm = 0; minBpm = null; maxBpm = null
        bpmHistogram.fill(0)
        peakBpm = null; peakTs = 0; holdStartTs = null; holdSecSaved = 0.0
        measuringPeakBpm = null; measuringPeakTs = 0; lastHrr = null
    }

    fun add(bpm: Int, ts: Long) {
        val prev = samples.lastOrNull()
        if (prev != null) {
            // Huecos > 10 s no se integran completos (señal perdida ≠ esfuerzo).
            val dt = min(10.0, max(0.0, (ts - prev.second) / 1000.0))
            integrate(prev.first, dt)
        }
        samples.add(bpm to ts)
        sumBpm += bpm
        if (bpm in bpmHistogram.indices) bpmHistogram[bpm]++
        minBpm = minBpm?.let { min(it, bpm) } ?: bpm
        maxBpm = maxBpm?.let { max(it, bpm) } ?: bpm
        updateHrr(bpm, ts)
    }

    private fun integrate(prevBpm: Int, dtSec: Double) {
        if (dtSec <= 0) return
        val zi = zoneIndexFor(prevBpm, prof.effectiveMaxHr)
        zoneSeconds[zi] += dtSec
        edwards += (dtSec / 60.0) * (zi + 1) // Edwards: min en zona × peso 1-5
        if (prof.validReserve && prof.validSex) {
            val hrr = ((prevBpm - prof.restHr!!).toDouble() /
                (prof.maxHr!! - prof.restHr!!)).coerceIn(0.0, 1.0)
            banister += (dtSec / 60.0) * banisterPerMin(hrr, prof)
        }
        keytelKcalPerMin(prevBpm, prof)?.let { kcal += (dtSec / 60.0) * it }
    }

    private fun resetPeak(bpm: Int, ts: Long) {
        peakBpm = bpm; peakTs = ts; holdStartTs = ts; holdSecSaved = 0.0
    }

    private fun updateHrr(bpm: Int, ts: Long) {
        val measuring = measuringPeakBpm
        if (measuring != null) {
            when {
                bpm >= measuring - 5 -> {
                    // Volvió a subir: no fue fin de esfuerzo, se cancela.
                    measuringPeakBpm = null
                    resetPeak(bpm, ts)
                }
                ts >= measuringPeakTs + 60_000 -> {
                    lastHrr = Hrr60(measuring - bpm, measuringPeakTs, measuring)
                    measuringPeakBpm = null
                    resetPeak(bpm, ts)
                }
            }
            return
        }
        val peak = peakBpm
        if (peak == null || bpm > peak) {
            resetPeak(bpm, ts)
            return
        }
        if (bpm >= peak - 5) {
            if (holdStartTs == null) holdStartTs = ts
            // peakTs = último instante junto al pico (fin de la meseta).
            if (bpm >= peak - 2) peakTs = ts
            return
        }
        // Por debajo de pico-5: ¿es una caída de verdad? El sostén se mide al
        // salir de la banda del pico y se conserva hasta decidir.
        holdStartTs?.let {
            holdSecSaved = (ts - it) / 1000.0
            holdStartTs = null
        }
        val effortOk = !prof.validRest || peak >= prof.restHr!! + 40
        if (bpm <= peak - 15 && holdSecSaved >= 10 && effortOk &&
            ts - peakTs <= 90_000
        ) {
            measuringPeakBpm = peak
            measuringPeakTs = peakTs
            if (ts >= peakTs + 60_000) updateHrr(bpm, ts) // caída detectada tarde
        } else if (bpm <= peak - 15 || ts - peakTs > 180_000) {
            resetPeak(bpm, ts) // pico viejo o caída sin sostén: nueva base
        }
    }

    fun snapshot(): MetricsSnapshot {
        val n = samples.size
        val last = samples.lastOrNull()
        val spanSec = if (n > 1) (last!!.second - samples.first().second) / 1000.0 else 0.0

        var driftPct: Double? = null
        if (spanSec > 600 && last != null) {
            val mid = samples.first().second + (last.second - samples.first().second) / 2
            var s1 = 0L; var c1 = 0; var s2 = 0L; var c2 = 0
            for ((bpm, ts) in samples) {
                if (ts <= mid) { s1 += bpm; c1++ } else { s2 += bpm; c2++ }
            }
            if (c1 > 0 && c2 > 0) {
                val avg1 = s1.toDouble() / c1
                driftPct = 100.0 * ((s2.toDouble() / c2) - avg1) / avg1
            }
        }

        val restSession: Int? = if (n > 0) {
            // Percentil 5 desde el histograma: primer BPM cuyo acumulado
            // alcanza el rango buscado (mismo criterio que ordenar).
            val rank = max(1, ceil(0.05 * n).toInt())
            var acc = 0
            var value = last?.first ?: 0
            for (bpm in bpmHistogram.indices) {
                acc += bpmHistogram[bpm]
                if (acc >= rank) {
                    value = bpm
                    break
                }
            }
            value
        } else null

        return MetricsSnapshot(
            count = n,
            currentBpm = last?.first,
            durationSec = spanSec,
            avgBpm = if (n > 0) sumBpm.toDouble() / n else null,
            minBpm = minBpm,
            maxBpm = maxBpm,
            pctMax = if (last != null && prof.validMax)
                100.0 * last.first / prof.maxHr!! else null,
            pctReserve = if (last != null && prof.validReserve)
                100.0 * (last.first - prof.restHr!!) /
                    (prof.maxHr!! - prof.restHr!!) else null,
            zoneIndex = last?.let { zoneIndexFor(it.first, prof.effectiveMaxHr) },
            zoneSeconds = zoneSeconds.toList(),
            edwardsTrimp = if (prof.validMax) edwards else null,
            banisterTrimp = if (prof.validReserve && prof.validSex) banister else null,
            kcalTotal = if (keytelKcalPerMin(0, prof) != null) kcal else null,
            kcalPerMin = last?.let { keytelKcalPerMin(it.first, prof) },
            driftPct = driftPct,
            hrr60 = lastHrr,
            restSessionBpm = restSession
        )
    }

    companion object {
        // Fracción de FCmáx desde la que empieza cada zona Z1..Z5.
        private val ZONE_THRESHOLDS = doubleArrayOf(0.00, 0.60, 0.70, 0.80, 0.90)

        fun zoneIndexFor(bpm: Int, maxHr: Int): Int {
            val pct = bpm.toDouble() / maxHr
            var idx = 0
            ZONE_THRESHOLDS.forEachIndexed { i, t -> if (pct >= t) idx = i }
            return idx
        }

        /** Keytel et al.: kJ/min desde FC, peso (kg), edad y sexo → kcal/min. */
        fun keytelKcalPerMin(bpm: Int, p: Profile): Double? {
            if (!p.validAge || !p.validWeight || !p.validSex) return null
            val kj = if (p.sex == 'H') {
                -55.0969 + 0.6309 * bpm + 0.1988 * p.weightKg!! + 0.2017 * p.ageYears!!
            } else {
                -20.4022 + 0.4472 * bpm - 0.1263 * p.weightKg!! + 0.074 * p.ageYears!!
            }
            return max(0.0, kj / 4.184)
        }

        /** Factor de Banister por minuto a una fracción de reserva (0..1). */
        fun banisterPerMin(hrr: Double, p: Profile): Double =
            if (p.sex == 'H') hrr * 0.64 * exp(1.92 * hrr)
            else hrr * 0.86 * exp(1.67 * hrr)
    }
}
