package de.frozican.n64tas

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import java.io.File
import java.io.FileOutputStream

/** Binder protocol between the UI process and the :core process. */
object CoreProto {
    const val DESCRIPTOR = "de.frozican.n64tas.ICore"
    const val INIT = 1
    const val RUN_FRAME = 2
    const val RESET = 3
    const val FRAME_SNAPSHOT = 4
    const val SERIALIZE_TO = 5
    const val UNSERIALIZE_FROM = 6
    const val READ_RAM = 7
    const val RAM_SIZE = 8
    const val AUDIO_RATE = 9
    const val GET_AUDIO = 10
    const val LAST_ERROR = 11
    const val PING = 12
}

/**
 * The emulation core runs in its own process (android:process=":core").
 *
 * v0.6 ran Mupen64Plus-Next inside the UI process: a native crash during
 * ROM load killed the whole app, so the user could not even open the log.
 * Now a core crash only kills this process; the UI survives, shows the
 * persisted log (fsynced per line) and can rebind a fresh core process.
 *
 * All transactions are serialised on one lock: the libretro core is
 * single-threaded from the frontend's point of view.
 */
class CoreService : Service() {
    private val lock = Any()

    override fun onCreate() {
        super.onCreate()
        AppLog.init(this)
        AppLog.installCrashHandler("core")
        Native.local = true
        val ok = NativeLocal.ensureLoaded()
        AppLog.log("CoreService onCreate v0.10 pid=${android.os.Process.myPid()} libtas loaded=$ok ${NativeLocal.loadError ?: ""}")
        // v0.9: native signal handler (SIGSEGV/SIGABRT/SIGBUS/SIGILL/SIGFPE only) + write()-log armed NOW, at service
        // start, long before any core dlopen (v0.7 armed it inside init
        // and no native line ever reached the log).
        if (ok) runCatching { NativeLocal.installLog(filesDir.absolutePath) }
            .onFailure { AppLog.log("installLog failed: $it") }
        AppLog.log("native installLog done")
    }

    override fun onBind(intent: Intent?): IBinder = binder

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == IBinder.INTERFACE_TRANSACTION) {
                reply?.writeString(CoreProto.DESCRIPTOR); return true
            }
            data.enforceInterface(CoreProto.DESCRIPTOR)
            if (code !in CoreProto.INIT..CoreProto.PING)
                return super.onTransact(code, data, reply, flags)
            synchronized(lock) {
                // v0.10 ROOT CAUSE of the v0.9 "core PING failed:
                // Unknown exception code: 19988": AIDL-style replies MUST
                // start with writeNoException(). The client calls
                // reply.readException() first, which reads an int exception
                // code — without this header it consumed the payload
                // itself (PING's pid 19988) as a bogus exception code and
                // threw, so EVERY transaction (PING, INIT, RUN_FRAME, ...)
                // failed even though the core process was alive and fine.
                // Write the header once, before any payload, for all codes.
                reply?.writeNoException()
                when (code) {
                    CoreProto.PING -> reply?.writeInt(android.os.Process.myPid())
                    CoreProto.INIT -> {
                        val core = data.readString() ?: ""
                        val rom = data.readString() ?: ""
                        val dir = data.readString() ?: ""
                        val software = data.readInt() != 0
                        AppLog.log("core INIT software=$software rom=$rom")
                        val ok = NativeLocal.init(core, rom, dir, software)
                        AppLog.log("core INIT -> $ok err=${NativeLocal.lastError()}")
                        reply?.writeInt(if (ok) 1 else 0)
                        reply?.writeString(NativeLocal.lastError())
                    }
                    CoreProto.RUN_FRAME -> {
                        NativeLocal.runFrame(data.readInt(), data.readInt(), data.readInt())
                        reply?.writeInt(1)
                    }
                    CoreProto.RESET -> { NativeLocal.reset(); reply?.writeInt(1) }
                    CoreProto.FRAME_SNAPSHOT -> {
                        val info = NativeLocal.frameInfo()
                        val w = info.getOrElse(0) { 0 }; val h = info.getOrElse(1) { 0 }
                        val px = NativeLocal.getFrame()
                        // Downscale to <=320x240: a 640x480 IntArray would
                        // exceed the ~1 MB Binder transaction limit.
                        val stepX = if (w > 320) 2 else 1
                        val stepY = if (h > 240) 2 else 1
                        val ow = if (w > 0) (w + stepX - 1) / stepX else 0
                        val oh = if (h > 0) (h + stepY - 1) / stepY else 0
                        val out = IntArray(ow * oh)
                        if (px.size >= w * h) {
                            var i = 0
                            for (y in 0 until oh) for (x in 0 until ow)
                                out[i++] = px[(y * stepY) * w + x * stepX]
                        }
                        reply?.writeInt(ow); reply?.writeInt(oh)
                        reply?.writeIntArray(out)
                    }
                    CoreProto.SERIALIZE_TO -> {
                        // ~16.8 MB state: via file, never via Binder.
                        val path = data.readString() ?: ""
                        val bytes = NativeLocal.serialize()
                        var ok = false
                        if (bytes != null) ok = runCatching {
                            FileOutputStream(File(path)).use { out ->
                                out.write(bytes); out.flush(); out.fd.sync()
                            }; true
                        }.getOrDefault(false)
                        reply?.writeInt(if (ok) 1 else 0)
                        reply?.writeString(NativeLocal.lastError())
                    }
                    CoreProto.UNSERIALIZE_FROM -> {
                        val path = data.readString() ?: ""
                        val bytes = runCatching { File(path).readBytes() }.getOrNull()
                        val ok = bytes != null && NativeLocal.unserialize(bytes)
                        reply?.writeInt(if (ok) 1 else 0)
                        reply?.writeString(NativeLocal.lastError())
                    }
                    CoreProto.READ_RAM -> {
                        val addr = data.readInt(); val len = data.readInt()
                        val bytes = NativeLocal.readRam(addr, len)
                        reply?.writeInt(if (bytes != null) 1 else 0)
                        if (bytes != null) reply?.writeByteArray(bytes) else Unit
                    }
                    CoreProto.RAM_SIZE -> reply?.writeInt(NativeLocal.ramSize())
                    CoreProto.AUDIO_RATE -> reply?.writeInt(NativeLocal.audioRate())
                    CoreProto.GET_AUDIO -> {
                        val s = NativeLocal.getAudio()
                        val bytes = ByteArray(s.size * 2)
                        for (i in s.indices) {
                            bytes[i * 2] = (s[i].toInt() and 0xFF).toByte()
                            bytes[i * 2 + 1] = (s[i].toInt() shr 8 and 0xFF).toByte()
                        }
                        reply?.writeByteArray(bytes)
                    }
                    CoreProto.LAST_ERROR -> reply?.writeString(NativeLocal.lastError())
                    else -> Unit // unreachable: range-checked above
                }
            }
            return true
        }
    }
}
