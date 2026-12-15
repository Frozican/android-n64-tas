package de.frozican.n64tas

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * Movie = one packed input per frame:
 * bits 0..13 buttons (BUTTONS), bits 14..21 stickX+128, bits 22..29 stickY+128.
 * Stick range -128..127, Y up-positive (N64 convention).
 */
class Movie {
    val inputs = mutableListOf<Int>()
    var romName: String = ""
    fun ensure(frame: Int) { while (inputs.size <= frame) inputs.add(pack(0, 0, 0)) }
    fun get(frame: Int): Int = if (frame in inputs.indices) inputs[frame] else pack(0, 0, 0)
    fun set(frame: Int, v: Int) { ensure(frame); inputs[frame] = v }
    fun buttons(frame: Int) = get(frame) and 0x3FFF
    fun stickX(frame: Int) = ((get(frame) shr 14) and 0xFF) - 128
    fun stickY(frame: Int) = ((get(frame) shr 22) and 0xFF) - 128
    fun setButtons(frame: Int, b: Int) = set(frame, pack(b, stickX(frame), stickY(frame)))
    fun setStick(frame: Int, x: Int, y: Int) = set(frame, pack(buttons(frame), x, y))
    fun toggle(frame: Int, button: Int) = setButtons(frame, buttons(frame) xor (1 shl button))

    fun toJson(): String {
        val arr = JSONArray(); inputs.forEach { arr.put(it) }
        return JSONObject()
            .put("format", "android-n64-tas").put("version", 1)
            .put("rom", romName).put("buttons", JSONArray(BUTTONS))
            .put("stick", "bits14-21=X+128, bits22-29=Y+128, Y up-positive")
            .put("inputs", arr).toString()
    }
    fun loadJson(text: String) {
        val o = JSONObject(text)
        romName = o.optString("rom")
        val arr = o.getJSONArray("inputs")
        inputs.clear(); for (i in 0 until arr.length()) inputs.add(arr.getInt(i))
    }

    /** Import a Mupen64 .m64 movie (1024-byte header, 4 bytes/sample,
     *  controller 1). Samples are controller polls, treated as frames. */
    fun loadM64(data: ByteArray) {
        require(data.size >= 1028) { "M64 file too small" }
        require(data[0] == 0x4D.toByte() && data[1] == 0x36.toByte() &&
            data[2] == 0x34.toByte() && data[3] == 0x1A.toByte()) { "Not an M64 file" }
        inputs.clear()
        var i = 1024
        while (i + 4 <= data.size) {
            val b0 = data[i].toInt() and 0xFF
            val b1 = data[i + 1].toInt() and 0xFF
            var v = 0
            if (b0 and 0x80 != 0) v = v or (1 shl 0)   // A
            if (b0 and 0x40 != 0) v = v or (1 shl 1)   // B
            if (b0 and 0x20 != 0) v = v or (1 shl 2)   // Z
            if (b0 and 0x10 != 0) v = v or (1 shl 3)   // Start
            if (b0 and 0x08 != 0) v = v or (1 shl 10)  // D-up
            if (b0 and 0x04 != 0) v = v or (1 shl 11)  // D-down
            if (b0 and 0x02 != 0) v = v or (1 shl 12)  // D-left
            if (b0 and 0x01 != 0) v = v or (1 shl 13)  // D-right
            if (b1 and 0x20 != 0) v = v or (1 shl 4)   // L
            if (b1 and 0x10 != 0) v = v or (1 shl 5)   // R
            if (b1 and 0x08 != 0) v = v or (1 shl 6)   // C-up
            if (b1 and 0x04 != 0) v = v or (1 shl 7)   // C-down
            if (b1 and 0x02 != 0) v = v or (1 shl 8)   // C-left
            if (b1 and 0x01 != 0) v = v or (1 shl 9)   // C-right
            inputs.add(pack(v, data[i + 2].toInt(), data[i + 3].toInt()))
            i += 4
        }
        require(inputs.isNotEmpty()) { "M64 contains no input samples" }
    }

    /** Export Mupen64 .m64 v3, reset-anchored, controller 1.
     *  Sync in mupen64-rr-lua is NOT guaranteed (poll vs VI timing). */
    fun toM64(): ByteArray {
        val out = ByteArrayOutputStream()
        fun u32(v: Int) { for (i in 0..3) out.write(v shr (8 * i) and 0xFF) }
        fun u16(v: Int) { out.write(v and 0xFF); out.write(v shr 8 and 0xFF) }
        out.write(byteArrayOf(0x4D, 0x36, 0x34, 0x1A)) // M64\x1A
        u32(3)                                        // version
        u32((System.currentTimeMillis() / 1000).toInt()) // uid
        u32(inputs.size)                              // VI frames
        u32(0)                                        // rerecords
        out.write(60)                                 // fps
        out.write(1)                                  // controllers
        u16(0)                                        // unused
        u32(inputs.size)                              // input samples
        u16(1)                                        // start type: from reset
        u16(0)                                        // unused
        u32(1)                                        // controller 1 present
        out.write(ByteArray(160))                     // reserved -> 0xC4
        out.write(ByteArray(4))                       // ext flags -> 0xC8
        val name = romName.take(32).toByteArray(Charsets.US_ASCII)
        out.write(name); out.write(ByteArray(32 - name.size)) // ROM name -> 0xE8
        u32(0)                                        // ROM CRC
        u16(0x45)                                     // country (NTSC-ish)
        out.write(ByteArray(56))                      // reserved -> 0x128
        val author = "Android N64 TAS".toByteArray(Charsets.US_ASCII)
        out.write(author); out.write(ByteArray(222 - author.size)) // -> 0x206
        out.write(ByteArray(256))                     // description -> 0x306
        // pad header to 1024 bytes
        val soFar = out.size()
        if (soFar < 1024) out.write(ByteArray(1024 - soFar))
        for (f in inputs.indices) {
            val v = buttons(f)
            var b0 = 0; var b1 = 0
            if (v shr 0 and 1 == 1) b0 = b0 or 0x80
            if (v shr 1 and 1 == 1) b0 = b0 or 0x40
            if (v shr 2 and 1 == 1) b0 = b0 or 0x20
            if (v shr 3 and 1 == 1) b0 = b0 or 0x10
            if (v shr 10 and 1 == 1) b0 = b0 or 0x08
            if (v shr 11 and 1 == 1) b0 = b0 or 0x04
            if (v shr 12 and 1 == 1) b0 = b0 or 0x02
            if (v shr 13 and 1 == 1) b0 = b0 or 0x01
            if (v shr 4 and 1 == 1) b1 = b1 or 0x20
            if (v shr 5 and 1 == 1) b1 = b1 or 0x10
            if (v shr 6 and 1 == 1) b1 = b1 or 0x08
            if (v shr 7 and 1 == 1) b1 = b1 or 0x04
            if (v shr 8 and 1 == 1) b1 = b1 or 0x02
            if (v shr 9 and 1 == 1) b1 = b1 or 0x01
            out.write(b0); out.write(b1)
            out.write(stickX(f) and 0xFF); out.write(stickY(f) and 0xFF)
        }
        return out.toByteArray()
    }

    companion object {
        fun pack(buttons: Int, x: Int, y: Int): Int =
            (buttons and 0x3FFF) or
                ((x.coerceIn(-128, 127) + 128) shl 14) or
                ((y.coerceIn(-128, 127) + 128) shl 22)
    }
}
