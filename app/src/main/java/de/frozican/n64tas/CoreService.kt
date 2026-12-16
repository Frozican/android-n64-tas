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
    const val RUN_FRAMES = 13 // batch: packed inputs -> frame+audio+ram in ONE transaction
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
        AppLog.log("CoreService onCreate v0.11 pid=${android.os.Process.myPid()} libtas loaded=$ok ${NativeLocal.loadError ?: ""}")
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
            if (code !in CoreProto.INIT..CoreProto.RUN_FRAMES)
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
                        // Native scaled copy (<=320x240, Binder-safe).
                        val scaled = NativeLocal.getFrameScaled()
                        reply?.writeInt(scaled.getOrElse(0) { 0 })
                        reply?.writeInt(scaled.getOrElse(1) { 0 })
                        reply?.writeIntArray(
                            if (scaled.size > 2) scaled.copyOfRange(2, scaled.size)
                            else IntArray(0))
                    }
                    CoreProto.RUN_FRAMES -> {
                        // v0.11: ONE Binder transaction per UI tick instead
                        // of runFrame+snapshot+audio+ramSize+readRam per
                        // frame (that round-trip chain was the slideshow).
                        val packed = data.createIntArray() ?: IntArray(0)
                        val wantRam = data.readInt() != 0
                        for (v in packed) {
                            NativeLocal.runFrame(v and 0x3FFF,
                                ((v shr 14) and 0xFF) - 128,
                                ((v shr 22) and 0xFF) - 128)
                        }
                        val scaled = NativeLocal.getFrameScaled()
                        reply?.writeInt(scaled.getOrElse(0) { 0 })
                        reply?.writeInt(scaled.getOrElse(1) { 0 })
                        reply?.writeIntArray(
                            if (scaled.size > 2) scaled.copyOfRange(2, scaled.size)
                            else IntArray(0))
                        val s = NativeLocal.getAudio()
                        val bytes = ByteArray(s.size * 2)
                        for (i in s.indices) {
                            bytes[i * 2] = (s[i].toInt() and 0xFF).toByte()
                            bytes[i * 2 + 1] = (s[i].toInt() shr 8 and 0xFF).toByte()
                        }
                        reply?.writeByteArray(bytes)
                        reply?.writeInt(NativeLocal.ramSize())
                        if (wantRam) {
                            val ram = NativeLocal.readRam(0, 16)
                            reply?.writeInt(if (ram != null) 1 else 0)
                            if (ram != null) reply?.writeByteArray(ram) else Unit
                        } else reply?.writeInt(0)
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
