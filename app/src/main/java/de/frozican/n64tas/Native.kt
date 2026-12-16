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
    external fun getFrameScaled(): IntArray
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
    @Volatile private var boundOnce = false
    // v0.9 anti-restart-loop: BIND_AUTO_CREATE makes Android restart a
    // crashed :core process forever while the binding is held (v0.8:
    // onCreate died -> restart -> died -> ...). On death we unbind, and
    // rebinds are rate-limited with exponential backoff + a hard cap on
    // consecutive failures; a successful PING resets the counter.
    @Volatile private var consecutiveDeaths = 0
    @Volatile private var nextBindAtMs = 0L
    private var boundLatch = CountDownLatch(1)
    private var lastErrorCache = ""
    private var filesDirPath = ""
    private var cachedAudioRate = 0
    private var cachedFrame: Triple<Int, Int, IntArray>? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            binder = service; binding = false; boundOnce = true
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

    private fun startBind(): Boolean {
        val ctx = appCtx ?: return false
        if (binder?.isBinderAlive == true) return true
        if (binding) return true
        val now = System.currentTimeMillis()
        if (now < nextBindAtMs) {
            AppLog.log("bindService(:core) skipped: backoff ${nextBindAtMs - now}ms deaths=$consecutiveDeaths")
            return false
        }
        if (consecutiveDeaths >= 5) {
            // Hard cap: only an explicit user ROM load after a cooldown
            // (ensureLoaded resets via tryResetDeathCap) may retry.
            AppLog.log("bindService(:core) skipped: death cap reached ($consecutiveDeaths)")
            return false
        }
        binding = true
        boundLatch = CountDownLatch(1)
        val intent = Intent(ctx, CoreService::class.java)
        val ok = runCatching {
            ctx.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (ok) boundOnce = true
        AppLog.log("bindService(:core) -> $ok")
        if (!ok) { binding = false; boundLatch.countDown() }
        return ok
    }

    private fun unbindQuietly() {
        // Dropping the binding is what stops Android from auto-restarting
        // the crashed :core process in a loop.
        if (!boundOnce) return
        boundOnce = false; binding = false
        runCatching { appCtx?.unbindService(connection) }
            .onFailure { AppLog.log("unbindService(:core): $it") }
    }

    private fun handleDeath() {
        val wasAlive = !coreDied
        coreDied = true
        binder = null
        consecutiveDeaths++
        val backoffMs = minOf(30_000L, 1_000L shl minOf(consecutiveDeaths - 1, 5))
        nextBindAtMs = System.currentTimeMillis() + backoffMs
        AppLog.log("core death #$consecutiveDeaths, unbinding, backoff ${backoffMs}ms")
        unbindQuietly()
        boundLatch.countDown()
        loadError = "Core-Prozess abgestürzt (native Crash beim Laden/Ausführen)"
        if (wasAlive) runCatching { onCoreDied?.invoke() }
    }

    /** Explicit user action (ROM load): allow retrying after the cap. */
    fun resetDeathCap() {
        if (consecutiveDeaths >= 5) {
            AppLog.log("core death cap reset by explicit load")
            consecutiveDeaths = 0; nextBindAtMs = 0L
        }
    }

    /** Wait (max 5 s) for the :core process. Call from a background thread. */
    fun ensureLoaded(): Boolean {
        if (local) return NativeLocal.ensureLoaded()
        if (binder?.isBinderAlive == true && pingCore()) { loadError = null; return true }
        if (!startBind()) {
            loadError = "Core-Service (:core) nicht erreichbar (Crash-Schutz/Backoff)"
            AppLog.log("ensureLoaded(core process) -> false (no bind)")
            return false
        }
        runCatching { boundLatch.await(5, TimeUnit.SECONDS) }
        // PING proves the process survived onCreate (v0.8 died there,
        // before onServiceConnected ever fired).
        val ok = binder?.isBinderAlive == true && pingCore()
        if (ok) { coreDied = false; consecutiveDeaths = 0; nextBindAtMs = 0L; loadError = null }
        else {
            loadError = "Core-Service (:core) nicht erreichbar"
            if (!coreDied) handleDeath() // unbind: stop auto-restart loop
        }
        AppLog.log("ensureLoaded(core process) -> $ok")
        return ok
    }

    /** Fallback-core retry: wait out the death backoff (cap 5 s), then bind. */
    fun ensureLoadedAfterDeath(): Boolean {
        val wait = nextBindAtMs - System.currentTimeMillis()
        if (wait > 0) runCatching { Thread.sleep(minOf(wait, 5_000L)) }
        return ensureLoaded()
    }

    private fun pingCore(): Boolean {
        val b = binder ?: return false
        if (!b.isBinderAlive) return false
        val data = Parcel.obtain(); val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(CoreProto.DESCRIPTOR)
            b.transact(CoreProto.PING, data, reply, 0)
            reply.readException()
            val pid = reply.readInt()
            AppLog.log("core PING -> pid=$pid")
            pid > 0
        } catch (t: Throwable) {
            AppLog.log("core PING failed: $t"); false
        } finally { data.recycle(); reply.recycle() }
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

    data class BatchResult(val w: Int, val h: Int, val pixels: IntArray,
        val audio: ShortArray, val ram: ByteArray?, val ramSize: Int)

    /** Run a batch of packed movie inputs in ONE Binder transaction and
     * get frame+audio (+optional RAM watch) back in the same reply. */
    fun runFrames(packed: IntArray, wantRam: Boolean): BatchResult? {
        if (local) {
            for (v in packed) NativeLocal.runFrame(v and 0x3FFF,
                ((v shr 14) and 0xFF) - 128, ((v shr 22) and 0xFF) - 128)
            val scaled = NativeLocal.getFrameScaled()
            return BatchResult(scaled.getOrElse(0) { 0 }, scaled.getOrElse(1) { 0 },
                if (scaled.size > 2) scaled.copyOfRange(2, scaled.size) else IntArray(0),
                NativeLocal.getAudio(),
                if (wantRam) NativeLocal.readRam(0, 16) else null,
                NativeLocal.ramSize())
        }
        var result: BatchResult? = null
        val sent = transact(CoreProto.RUN_FRAMES, { p ->
            p.writeIntArray(packed); p.writeInt(if (wantRam) 1 else 0)
        }, { r ->
            val w = r.readInt(); val h = r.readInt()
            val px = r.createIntArray() ?: IntArray(0)
            val bytes = r.createByteArray() ?: ByteArray(0)
            val audio = ShortArray(bytes.size / 2) { i ->
                ((bytes[i * 2].toInt() and 0xFF) or (bytes[i * 2 + 1].toInt() shl 8)).toShort()
            }
            val ramSize = r.readInt()
            val ram = if (r.readInt() != 0) r.createByteArray() else null
            result = BatchResult(w, h, px, audio, ram, ramSize)
        })
        if (sent) cachedFrame = result?.let { Triple(it.w, it.h, it.pixels) }
        return if (sent) result else null
    }

    /** Serialize straight to a file in the core process; the UI keeps only
     * the path (state is ~16.8 MB — never copy it through Binder/memory). */
    fun serializeToFile(path: String): Boolean {
        if (local) {
            val bytes = NativeLocal.serialize() ?: return false
            return runCatching { File(path).writeBytes(bytes); true }.getOrDefault(false)
        }
        var ok = false
        val sent = transact(CoreProto.SERIALIZE_TO, { it.writeString(path) }, { r ->
            ok = r.readInt() != 0; lastErrorCache = r.readString() ?: ""
        })
        return sent && ok
    }

    fun unserializeFromFile(path: String): Boolean {
        if (local) {
            val bytes = runCatching { File(path).readBytes() }.getOrNull() ?: return false
            return NativeLocal.unserialize(bytes)
        }
        var ok = false
        val sent = transact(CoreProto.UNSERIALIZE_FROM, { it.writeString(path) }, { r ->
            ok = r.readInt() != 0; lastErrorCache = r.readString() ?: ""
        })
        return sent && ok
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
