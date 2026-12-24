package com.brun3y.hrbridge

/**
 * Parser de la característica Heart Rate Measurement (0x2A37) del perfil
 * estándar Bluetooth Heart Rate (0x180D).
 *
 * Formato: byte de flags + BPM (uint8 o uint16 LE según flag bit 0)
 * + [energía gastada uint16 si bit 3] + [intervalos RR uint16 LE en
 * unidades de 1/1024 s si bit 4].
 *
 * El GT 6 Pro validado manda BPM + contacto, sin RR; el parser los incluye
 * igual si algún firmware los emite.
 */
object HrParser {

    data class Sample(val bpm: Int, val rrMs: List<Int>)

    fun parse(data: ByteArray): Sample? {
        if (data.isEmpty()) return null
        val flags = data[0].toInt() and 0xFF
        var offset = 1

        val bpm: Int = if (flags and 0x01 != 0) {
            // BPM en uint16 little-endian.
            if (data.size < offset + 2) return null
            val v = (data[offset].toInt() and 0xFF) or
                ((data[offset + 1].toInt() and 0xFF) shl 8)
            offset += 2
            v
        } else {
            if (data.size < offset + 1) return null
            val v = data[offset].toInt() and 0xFF
            offset += 1
            v
        }

        // Bit 3: campo "Energy Expended" (uint16) presente; se salta.
        if (flags and 0x08 != 0) offset += 2

        // Bit 4: intervalos RR (uint16 LE, unidades de 1/1024 de segundo).
        val rrMs = mutableListOf<Int>()
        if (flags and 0x10 != 0) {
            while (offset + 1 < data.size) {
                val raw = (data[offset].toInt() and 0xFF) or
                    ((data[offset + 1].toInt() and 0xFF) shl 8)
                rrMs.add(raw * 1000 / 1024)
                offset += 2
            }
        }

        return Sample(bpm, rrMs)
    }
}
