package no.oktodrive.app

/** A binding uses both the Android key code and the measured device scan code. */
internal data class HardwareButton(val keyCode: Int, val scanCode: Int) {
    fun matches(code: Int, scan: Int) = keyCode == code && scanCode == scan
}

internal class HardwareButtonState {
    private var held = false
    fun isHeld() = held
    fun press(repeat: Int): Boolean {
        if (held || repeat != 0) return false
        held = true
        return true
    }
    fun release(): Boolean {
        val wasHeld = held
        held = false
        return wasHeld
    }
}
