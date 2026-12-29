package com.brun3y.hrbridge

/**
 * Coordinador de cámara: una sola captura a la vez en todo el proceso.
 * El video WebRTC (VideoStreamer) y el modo Instagram Live
 * (InstagramLiveStreamer) nunca abren la cámara al mismo tiempo; quien
 * llegue segundo recibe un error claro en vez de pelear por el HAL.
 */
object CameraOwner {
    enum class Owner { NONE, WEBRTC, INSTAGRAM }

    @Volatile
    var current: Owner = Owner.NONE
        private set

    @Synchronized
    fun acquire(owner: Owner): Boolean {
        if (current == Owner.NONE || current == owner) {
            current = owner
            return true
        }
        return false
    }

    @Synchronized
    fun release(owner: Owner) {
        if (current == owner) current = Owner.NONE
    }
}
