package de.frozican.n64tas

object Native {
    // Lazy + defensive: loading libtas must never crash app startup.
    // It is only loaded when the user explicitly loads a ROM.
    var loadError: String? = null
        private set
    private var loaded = false
    fun ensureLoaded(): Boolean {
        if (loaded) return true
        return try {
            System.loadLibrary("tas"); loaded = true; loadError = null; true
        } catch (t: Throwable) {
            loadError = t.toString(); false
        }
    }
    external fun init(corePath: String, romPath: String, dir: String, software: Boolean): Boolean
    /** buttons = 14-bit N64 mask, stick X/Y -128..127 (Y up-positive). */
    external fun runFrame(buttons: Int, stickX: Int, stickY: Int)
    external fun reset()
    external fun frameInfo(): IntArray
    external fun getFrame(): IntArray
    external fun serialize(): ByteArray?
    external fun unserialize(data: ByteArray): Boolean
    external fun readRam(addr: Int, len: Int): ByteArray?
    external fun ramSize(): Int
    external fun audioRate(): Int
    external fun getAudio(): ShortArray
    external fun lastError(): String
    external fun nativeLog(msg: String)
}

/** N64 buttons; bit i of a movie input = BUTTONS[i]. */
val BUTTONS = listOf("A","B","Z","Start","L","R","C↑","C↓","C←","C→","D↑","D↓","D←","D→")
val BUTTON_SHORT = listOf("A","B","Z","Sta","L","R","C↑","C↓","C←","C→","↑","↓","←","→")
fun inputToString(v: Int): String =
    BUTTONS.indices.filter { v shr it and 1 == 1 }.joinToString("+") { BUTTONS[it] }.ifEmpty { "-" }
