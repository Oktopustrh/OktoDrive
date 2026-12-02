package no.oktodrive.app

/**
 * Transport boundary for the TS3 full-client adapter. No ServerQuery audio.
 * Adapter must synchronously stop capture/playback and discard queued audio.
 * Network mute signalling is separate from local safety.
 */
internal interface TeamSpeakTransport {
    fun setTransmit(enabled: Boolean)
    fun setPlayback(enabled: Boolean)
    fun disconnect()
}

internal class TeamSpeakEngine(private val transport: TeamSpeakTransport) {
    private var connected = false
    private var muted = false
    private var held = false
    private var requireRelease = false

    @Synchronized fun onConnectionChanged(ready: Boolean) {
        if (!ready || !connected) {
            requireRelease = requireRelease || held
            held = false
        }
        connected = ready
        applyAudio()
    }

    @Synchronized fun setMuted(value: Boolean) {
        if (value) requireRelease = requireRelease || held
        muted = value
        if (value) held = false
        applyAudio()
    }

    @Synchronized fun onPtt(pressed: Boolean) {
        if (!pressed) {
            held = false
            requireRelease = false
        } else if (!connected || muted || requireRelease) {
            requireRelease = true
            held = false
        } else {
            held = true
        }
        applyAudio()
    }

    @Synchronized fun cancelPtt() {
        held = false
        requireRelease = true
        applyAudio()
    }

    @Synchronized fun disconnect() {
        connected = false
        held = false
        requireRelease = true
        try { applyAudio() } finally { transport.disconnect() }
    }

    private fun applyAudio() {
        val transmit = connected && !muted && held && !requireRelease
        if (!transmit) {
            try { transport.setTransmit(false) }
            finally { transport.setPlayback(connected && !muted) }
        } else {
            transport.setPlayback(true)
            transport.setTransmit(true)
        }
    }
}
