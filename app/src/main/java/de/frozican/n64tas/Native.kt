package de.frozican.n64tas

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Direct JNI into libtas.so. Only ever called inside the :core process. */
object NativeLocal {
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
    external fun installLog(dir: String)
}

/**
 * UI-process proxy for the core. Every call is a synchronous Binder
 * transaction to CoreService in the :core process, so a native crash in
 * Mupen64Plus-Next kills only that process — the UI stays alive and can
 * show the persisted log. API-compatible with the old in-process Native.
 */
object Native {
    /** True inside the :core process (delegate straight to JNI). */
    @Volatile var local = false
    var loadError: String? = null
        private set
    /** Set when the core process died; cleared on successful rebind/init. */
    @Volatile var coreDied = false
        private set
    /** Called (on an arbitrary thread) when the core process dies. */
    var onCoreDied: (() -> Unit)? = null

    private var appCtx: Context? = null
    @Volatile private var binder: IBinder? = null
    @Volatile private var binding = false
    private var boundLatch = CountDownLatch(1)
    private var lastErrorCache = ""
    private var filesDirPath = ""
    private var cachedAudioRate = 0
    private var cachedFrame: Triple<Int, Int, IntArray>? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            binder = service; binding = false
            AppLog.log("core service connected")
            runCatching {
                service?.linkToDeath({
                    AppLog.log("core process DIED (linkToDeath)")
                    handleDeath()
                }, 0)
            }
            boundLatch.countDown()
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            AppLog.log("core service disconnected")
            binder = null; binding = false
            handleDeath()
        }
        override fun onBindingDied(name: ComponentName?) {
            AppLog.log("core binding died")
            binder = null; binding = false
            handleDeath()
        }
        override fun onNullBinding(name: ComponentName?) {
            AppLog.log("core service null binding")
            binding = false; boundLatch.countDown()
        }
    }

    fun bind(ctx: Context) {
        if (local) return
        appCtx = ctx.applicationContext
        startBind()
    }

    private fun startBind() {
        val ctx = appCtx ?: return
        if (binder?.isBinderAlive == true || binding) return
        binding = true
        boundLatch = CountDownLatch(1)
        val intent = Intent(ctx, CoreService::class.java)
        val ok = runCatching {
            ctx.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        AppLog.log("bindService(:core) -> $ok")
        if (!ok) { binding = false; boundLatch.countDown() }
    }

    private fun handleDeath() {
        val wasAlive = !coreDied
        coreDied = true
        binder = null
        loadError = "Core-Prozess abgestürzt (native Crash beim Laden/Ausführen)"
        if (wasAlive) runCatching { onCoreDied?.invoke() }
    }

    /** Wait (max 5 s) for the :core process. Call from a background thread. */
    fun ensureLoaded(): Boolean {
        if (local) return NativeLocal.ensureLoaded()
        if (binder?.isBinderAlive == true) { loadError = null; return true }
        startBind()
        runCatching { boundLatch.await(5, TimeUnit.SECONDS) }
        val ok = binder?.isBinderAlive == true
        if (ok) { coreDied = false; loadError = null }
        else loadError = "Core-Service (:core) nicht erreichbar"
        AppLog.log("ensureLoaded(core process) -> $ok")
        return ok
    }

    private fun transact(code: Int, fill: (Parcel) -> Unit, read: (Parcel) -> Unit): Boolean {
        if (local) return false // local callers use NativeLocal directly
        val b = binder
        if (b == null || !b.isBinderAlive) {
            if (!ensureLoaded()) return false
        }
        val bb = binder ?: return false
        val data = Parcel.obtain(); val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(CoreProto.DESCRIPTOR)
            fill(data)
            bb.transact(code, data, reply, 0)
            reply.readException()
            read(reply)
            true
        } catch (e: DeadObjectException) {
            AppLog.log("transact $code: DeadObjectException (core crashed)")
            handleDeath(); false
        } catch (e: RemoteException) {
            AppLog.log("transact $code: RemoteException $e")
            if (bb.isBinderAlive) false else { handleDeath(); false }
        } catch (t: Throwable) {
            AppLog.log("transact $code failed: $t"); false
        } finally {
            data.recycle(); reply.recycle()
        }
    }

    fun init(corePath: String, romPath: String, dir: String, software: Boolean): Boolean {
        if (local) return NativeLocal.init(corePath, romPath, dir, software)
        filesDirPath = dir; cachedAudioRate = 0; cachedFrame = null
        coreDied = false
        var ok = false
        val sent = transact(CoreProto.INIT, { p ->
            p.writeString(corePath); p.writeString(romPath)
            p.writeString(dir); p.writeInt(if (software) 1 else 0)
        }, { r ->
            ok = r.readInt() != 0
            lastErrorCache = r.readString() ?: ""
        })
        AppLog.log("Native.init sent=$sent ok=$ok coreDied=$coreDied err=$lastErrorCache")
        if (!sent && coreDied) lastErrorCache = loadError ?: lastErrorCache
        return sent && ok
    }

    /** buttons = 14-bit N64 mask, stick X/Y -128..127 (Y up-positive). */
    fun runFrame(buttons: Int, stickX: Int, stickY: Int) {
        if (local) { NativeLocal.runFrame(buttons, stickX, stickY); return }
        transact(CoreProto.RUN_FRAME, { p ->
            p.writeInt(buttons); p.writeInt(stickX); p.writeInt(stickY)
        }, { it.readInt() })
    }

    fun reset() {
        if (local) { NativeLocal.reset(); return }
        transact(CoreProto.RESET, {}, { it.readInt() })
    }

    /** One transaction: width, height, ARGB pixels (<=320x240). */
    fun frameSnapshot(): Triple<Int, Int, IntArray> {
        if (local) {
            val info = NativeLocal.frameInfo()
            return Triple(info.getOrElse(0) { 0 }, info.getOrElse(1) { 0 }, NativeLocal.getFrame())
        }
        var result = Triple(0, 0, IntArray(0))
        transact(CoreProto.FRAME_SNAPSHOT, {}, { r ->
            val w = r.readInt(); val h = r.readInt()
            val px = r.createIntArray() ?: IntArray(0)
            result = Triple(w, h, px)
        })
        cachedFrame = result
        return result
    }

    fun frameInfo(): IntArray {
        val f = cachedFrame ?: frameSnapshot()
        return intArrayOf(f.first, f.second)
    }

    fun getFrame(): IntArray = frameSnapshot().third

    fun serialize(): ByteArray? {
        if (local) return NativeLocal.serialize()
        if (filesDirPath.isEmpty()) return null
        val path = File(filesDirPath, "core-state-out.bin").absolutePath
        var ok = false
        val sent = transact(CoreProto.SERIALIZE_TO, { it.writeString(path) }, { r ->
            ok = r.readInt() != 0; lastErrorCache = r.readString() ?: ""
        })
        if (!sent || !ok) return null
        return runCatching { File(path).readBytes() }.getOrNull()
    }

    fun unserialize(data: ByteArray): Boolean {
        if (local) return NativeLocal.unserialize(data)
        if (filesDirPath.isEmpty()) return false
        val file = File(filesDirPath, "core-state-in.bin")
        runCatching {
            FileOutputStream(file).use { out -> out.write(data); out.flush(); out.fd.sync() }
        }.onFailure { return false }
        var ok = false
        val sent = transact(CoreProto.UNSERIALIZE_FROM, { it.writeString(file.absolutePath) }, { r ->
            ok = r.readInt() != 0; lastErrorCache = r.readString() ?: ""
        })
        return sent && ok
    }

    fun readRam(addr: Int, len: Int): ByteArray? {
        if (local) return NativeLocal.readRam(addr, len)
        var result: ByteArray? = null
        transact(CoreProto.READ_RAM, { p -> p.writeInt(addr); p.writeInt(len) }, { r ->
            if (r.readInt() != 0) result = r.createByteArray()
        })
        return result
    }

    fun ramSize(): Int {
        if (local) return NativeLocal.ramSize()
        var v = 0
        transact(CoreProto.RAM_SIZE, {}, { v = it.readInt() })
        return v
    }

    fun audioRate(): Int {
        if (local) return NativeLocal.audioRate()
        if (cachedAudioRate > 0) return cachedAudioRate
        var v = 44100
        transact(CoreProto.AUDIO_RATE, {}, { v = it.readInt() })
        if (v > 0) cachedAudioRate = v
        return v
    }

    fun getAudio(): ShortArray {
        if (local) return NativeLocal.getAudio()
        var result = ShortArray(0)
        transact(CoreProto.GET_AUDIO, {}, { r ->
            val bytes = r.createByteArray() ?: ByteArray(0)
            result = ShortArray(bytes.size / 2) { i ->
                ((bytes[i * 2].toInt() and 0xFF) or (bytes[i * 2 + 1].toInt() shl 8)).toShort()
            }
        })
        return result
    }

    fun lastError(): String =
        if (local) NativeLocal.lastError() else lastErrorCache

    fun nativeLog(msg: String) {
        // Same log file in both processes; AppLog fsyncs every line.
        AppLog.log("[app] $msg")
    }
}

/** N64 buttons; bit i of a movie input = BUTTONS[i]. */
val BUTTONS = listOf("A","B","Z","Start","L","R","C↑","C↓","C←","C→","D↑","D↓","D←","D→")
val BUTTON_SHORT = listOf("A","B","Z","Sta","L","R","C↑","C↓","C←","C→","↑","↓","←","→")
fun inputToString(v: Int): String =
    BUTTONS.indices.filter { v shr it and 1 == 1 }.joinToString("+") { BUTTONS[it] }.ifEmpty { "-" }
