package de.frozican.n64tas

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.ProgressBar
import android.widget.Toast
import android.app.ProgressDialog
import java.io.File

class GameView(ctx: android.content.Context) : View(ctx) {
    var bitmap: Bitmap? = null
    private val paint = Paint().apply { isFilterBitmap = false }
    override fun onDraw(c: Canvas) {
        c.drawColor(Color.BLACK)
        val b = bitmap ?: run {
            paint.color = Color.WHITE; paint.textSize = 44f
            c.drawText(L.t("☰ Menü → ROM laden", "☰ Menu → Load ROM"), 40f, height / 2f, paint); return
        }
        // Always present 4:3 (angrylion may deliver 640x240 for a 320x240 game)
        val scale = minOf(width.toFloat() / 4f, height.toFloat() / 3f)
        val w = (4 * scale).toInt(); val h = (3 * scale).toInt()
        val x = (width - w) / 2; val y = (height - h) / 2
        c.drawBitmap(b, Rect(0, 0, b.width, b.height), Rect(x, y, x + w, y + h), paint)
    }
}

class MainActivity : Activity() {
    private val movie = Movie()
    private var romLoaded = false
    private var playing = false
    // Default PLAYBACK: pressing Play must never overwrite existing piano-roll
    // inputs. Only explicit REC mode records/overwrites movie frames.
    private var recordMode = false
    private var frame = 0
    private var liveButtons = 0
    private var liveStickX = 0
    private var liveStickY = 0
    private var speedIdx = 2
    private val speeds = doubleArrayOf(0.25, 0.5, 1.0, 2.0, 4.0)
    private var slot = 1
    private val snapshots = sortedMapOf<Int, String>() // frame -> state file path (state ~16.8 MB, never in UI memory)
    private val handler = Handler(Looper.getMainLooper())
    private var accumulator = 0.0
    private var lastTick = 0L

    private lateinit var game: GameView
    private lateinit var piano: PianoRollView
    private lateinit var stickPad: StickPadView
    private lateinit var info: TextView
    private lateinit var playBtn: Button
    private lateinit var modeBtn: Button
    private lateinit var speedBtn: Button
    private lateinit var slotBtn: Button
    private lateinit var drawer: LinearLayout
    private lateinit var scrim: View
    private var soundOn = true
    private var softwareMode = false
    private var currentRomFile: File? = null
    private var currentRomName = ""
    private var ramWatch = true
    private var audioTrack: AudioTrack? = null
    private var audioRate = 0
    @Volatile private var loading = false
    private var crashDialogShown = false

    @Volatile private var playThread: Thread? = null
    @Volatile private var fpsEma = 0.0
    private var lastPianoDrawMs = 0L
    private var lastRamMs = 0L
    private var cachedRamText = ""

    /**
     * v0.11 playback loop on a background thread: ONE batched Binder
     * transaction per tick (run N frames + frame + audio + RAM), UI only
     * draws the result. Before: per frame on the UI thread runFrame +
     * frameSnapshot + getAudio + ramSize + readRam (5 Binder round trips)
     * + piano/stick/info redraw — a slideshow even before emulation cost.
     */
    private fun playLoop() {
        lastTick = 0; accumulator = 0.0
        while (playing) {
            val now = System.nanoTime()
            if (lastTick != 0L) accumulator += (now - lastTick) / 1e9 * 60.0 * speeds[speedIdx]
            lastTick = now
            var n = accumulator.toInt(); accumulator -= n
            if (n <= 0) { Thread.sleep(2); continue }
            if (n > 120) { n = 120; accumulator = 0.0 } // drop backlog, stay realtime
            // Split at snapshot boundary so a snapshot is the state BEFORE it.
            if (frame > 0 && frame % SNAPSHOT_EVERY == 0 && !snapshots.containsKey(frame))
                snapshotAt(frame)
            val toBoundary = SNAPSHOT_EVERY - (frame % SNAPSHOT_EVERY)
            if (n > toBoundary) { accumulator += (n - toBoundary); n = toBoundary }
            val packed = IntArray(n)
            for (i in 0 until n) {
                val f = frame + i
                if (recordMode) movie.set(f, Movie.pack(liveButtons, liveStickX, liveStickY))
                packed[i] = movie.get(f)
            }
            val t0 = System.nanoTime()
            val wantRam = ramWatch && System.currentTimeMillis() - lastRamMs > 500
            val result = Native.runFrames(packed, wantRam)
            if (result == null) { // core died; onCoreDied shows the log
                playing = false
                runOnUiThread { updateLabels() }
                break
            }
            if (wantRam) lastRamMs = System.currentTimeMillis()
            frame += n
            val dt = (System.nanoTime() - t0) / 1e9
            if (dt > 0) {
                val fps = n / dt
                fpsEma = if (fpsEma == 0.0) fps else fpsEma * 0.8 + fps * 0.2
            }
            pumpAudio(result.audio)
            runOnUiThread { refreshLite(result) }
        }
        playThread = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.init(this)
        AppLog.installCrashHandler("ui")
        val prevCrash = AppLog.previousLoadCrash()
        if (prevCrash == null) AppLog.rotate() // keep crash log intact otherwise
        AppLog.log("MainActivity onCreate v0.11 prevLoadCrash=$prevCrash")
        Native.onCoreDied = { runOnUiThread { onCoreDied() } }
        Native.bind(this) // core runs in :core process; bind early
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        L.lang = prefs.getString("lang", "de") ?: "de"
        soundOn = prefs.getBoolean("sound", true)
        // v0.11: Hardware mode (GLideN64 + dynarec + HLE RSP + audio) is
        // the DEFAULT. Safe/software mode (angrylion + cached interpreter)
        // was a slideshow as the default; it is now only the automatic
        // fallback if HW init/load fails or the core dies, and can still
        // be forced in the ☰ menu. One-time migration flips existing
        // installs (which v0.6 forced into safe mode) back to HW.
        if (!prefs.getBoolean("v11hwDefault", false)) {
            prefs.edit().putBoolean("v11hwDefault", true)
                .putBoolean("software", false).apply()
        }
        softwareMode = prefs.getBoolean("software", false)
        ramWatch = prefs.getBoolean("ram", true)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.rgb(18, 18, 24))
        }
        // top bar with hamburger menu
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.rgb(28, 28, 40)); setPadding(4, 4, 12, 4)
        }
        topBar.addView(Button(this).apply {
            text = "☰"; textSize = 22f; setPadding(18, 2, 18, 2)
            setOnClickListener { setDrawer(true) }
        })
        topBar.addView(TextView(this).apply {
            text = "N64 TAS"; setTextColor(Color.WHITE); textSize = 18f
        })
        root.addView(topBar)
        game = GameView(this)
        root.addView(game, LinearLayout.LayoutParams(-1, 0, 1.15f))
        info = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 14f; setPadding(16, 6, 16, 6)
            text = L.t("N64 TAS — ☰ Menü → ROM laden", "N64 TAS — ☰ Menu → Load ROM")
        }
        root.addView(info)
        root.addView(row(
            btn("▶ Play") { togglePlay() }.also { playBtn = it },
            btn(L.t("Frame ›", "Frame ›")) { pause(); stepFrame(); discardAudio(); refresh() },
            btn("‹‹ 60") { pause(); seekTo(maxOf(0, frame - 60)) },
            btn("▶ PLAYBACK") { recordMode = !recordMode; updateLabels() }.also { modeBtn = it },
            btn("1×") { speedIdx = (speedIdx + 1) % speeds.size; updateLabels() }.also { speedBtn = it },
        ))
        // live gamepad (for REC mode)
        root.addView(row(
            padBtn("D←", 12), padBtn("D↑", 10), padBtn("D↓", 11), padBtn("D→", 13),
            padBtn("C←", 8), padBtn("C↑", 6), padBtn("C↓", 7), padBtn("C→", 9),
            padBtn("B", 1), padBtn("A", 0), padBtn("Z", 2), padBtn("Sta", 3),
            padBtn("L", 4), padBtn("R", 5),
        ))
        // live analog stick pad (drag = stick, position persists on
        // release) + explicit ◎ center button next to it (double-tap
        // centering was unreliable).
        stickPad = StickPadView(this).apply { onStick = { x, y -> onLiveStick(x, y) } }
        val stickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        stickRow.addView(stickPad, LinearLayout.LayoutParams(0, 220, 1f))
        stickRow.addView(Button(this).apply {
            text = "◎\nStick\n0,0"; textSize = 15f
            setOnClickListener { stickPad.center() }
        }, LinearLayout.LayoutParams(190, 220))
        root.addView(stickRow)
        piano = PianoRollView(this).apply {
            movie = this@MainActivity.movie
            onEdit = { f ->
                snapshots.keys.removeAll { it > f }
                if (f < frame) info.text = L.t(
                    "Frame $f editiert — Frame-Nummer antippen zum Seeken, dann Play",
                    "Frame $f edited — tap frame number to seek, then Play")
                autosave()
            }
            onSeek = { f -> pause(); seekTo(f) }
            onStickEdit = { f, axis -> editStick(f, axis) }
        }
        root.addView(piano, LinearLayout.LayoutParams(-1, 0, 1f))
        // drawer overlay: scrim + sliding menu panel from the left
        val frameLayout = FrameLayout(this)
        frameLayout.addView(root, FrameLayout.LayoutParams(-1, -1))
        scrim = View(this).apply {
            setBackgroundColor(Color.argb(150, 0, 0, 0)); visibility = View.GONE
            setOnClickListener { setDrawer(false) }
        }
        frameLayout.addView(scrim, FrameLayout.LayoutParams(-1, -1))
        drawer = buildDrawer()
        frameLayout.addView(drawer, FrameLayout.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.78).toInt(), -1, Gravity.START))
        drawer.post { drawer.translationX = -drawer.width.toFloat(); drawer.visibility = View.GONE }
        setContentView(frameLayout)
        // v0.5: NEVER auto-load ROM/core on startup. v0.4 auto-restored the
        // last ROM + seeked to the saved frame in onCreate, so a core crash
        // became an unopenable crash loop. Startup is UI-only; the core is
        // loaded lazily when the user explicitly loads a ROM (menu).
        val crashedBefore = prefs.getBoolean("startupGuard", false)
        prefs.edit().putBoolean("startupGuard", true).remove("frame").apply()
        if (crashedBefore) {
            // Previous start never finished: clear possibly bad state.
            runCatching { File(filesDir, "autosave.json").delete() }
            info.text = L.t("Letzter Start ist abgestürzt — Zustand zurückgesetzt. ☰ → ROM laden",
                "Last start crashed — state reset. ☰ → Load ROM")
        } else {
            val movieFile = File(filesDir, "autosave.json")
            if (movieFile.exists() && movieFile.length() in 1..20_000_000)
                runCatching { movie.loadJson(movieFile.readText()) }
                    .onFailure { runCatching { movieFile.delete() } }
            if (File(filesDir, "rom.z64").exists())
                info.text = L.t("N64 TAS — ☰ Menü → Letzte ROM laden (oder ROM laden)",
                    "N64 TAS — ☰ Menu → Load last ROM (or Load ROM)")
        }
        updateLabels(); refresh()
        // Startup reached the end: clear the crash guard.
        handler.post { prefs.edit().putBoolean("startupGuard", false).apply() }
        if (prevCrash != null) handler.post { showPreviousCrashDialog(prevCrash) }
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
        views.forEach { addView(it, LinearLayout.LayoutParams(0, -2, 1f)) }
    }
    private fun btn(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; textSize = 13f; setPadding(2, 8, 2, 8)
        setOnClickListener { onClick() }
    }
    private fun padBtn(label: String, bit: Int) = Button(this).apply {
        text = label; textSize = 13f; setPadding(0, 10, 0, 10)
        setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> liveButtons = liveButtons or (1 shl bit)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    liveButtons = liveButtons and (1 shl bit).inv()
            }
            true
        }
    }
    private fun setDrawer(open: Boolean) {
        if (open) {
            drawer.visibility = View.VISIBLE; scrim.visibility = View.VISIBLE
            drawer.animate().translationX(0f).setDuration(180).start()
        } else {
            scrim.visibility = View.GONE
            drawer.animate().translationX(-drawer.width.toFloat()).setDuration(180)
                .withEndAction { drawer.visibility = View.GONE }.start()
        }
    }
    @Deprecated("back closes drawer first")
    override fun onBackPressed() {
        if (drawer.visibility == View.VISIBLE) setDrawer(false) else super.onBackPressed()
    }
    private fun menuItem(label: String, action: () -> Unit) = Button(this).apply {
        text = label; textSize = 16f; gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setPadding(36, 22, 16, 22)
        setOnClickListener { setDrawer(false); action() }
    }
    private fun menuHeader(label: String) = TextView(this).apply {
        text = label; setTextColor(Color.rgb(150, 150, 175)); textSize = 13f
        setPadding(36, 26, 16, 6)
    }
    private fun buildDrawer(): LinearLayout {
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        lateinit var soundItem: Button
        lateinit var ramItem: Button
        lateinit var speedItem: Button
        fun soundLabel() = L.t("🔊 Ton: ${if (soundOn) "AN" else "AUS"}", "🔊 Sound: ${if (soundOn) "ON" else "OFF"}")
        fun ramLabel() = L.t("RAM-Watch: ${if (ramWatch) "AN" else "AUS"}", "RAM watch: ${if (ramWatch) "ON" else "OFF"}")
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.rgb(26, 26, 38))
        }
        panel.addView(TextView(this).apply {
            text = "🍄 N64 TAS"; setTextColor(Color.WHITE); textSize = 20f
            setPadding(36, 36, 16, 4)
        })
        panel.addView(menuHeader(L.t("DATEI", "FILE")))
        panel.addView(menuItem(L.t("📂 ROM laden", "📂 Load ROM")) { pickFile(REQ_ROM) })
        panel.addView(menuItem(L.t("↩ Letzte ROM laden", "↩ Load last ROM")) {
            val f = listOf(File(filesDir, "rom.z64"), File(filesDir, "rom.n64"),
                File(filesDir, "rom.v64")).firstOrNull { it.exists() }
            if (f == null) toast(L.t("Keine ROM gespeichert", "No ROM saved yet"))
            else loadRom(f, movie.romName.ifEmpty { f.name }) })
        panel.addView(menuItem(L.t("💾 Movie speichern (JSON)", "💾 Save movie (JSON)")) {
            createFile(REQ_MOVIE_SAVE, "movie.json", "application/json") })
        panel.addView(menuItem(L.t("📥 Movie laden (JSON)", "📥 Load movie (JSON)")) { pickFile(REQ_MOVIE_LOAD) })
        panel.addView(menuItem(L.t("⬇ .m64 exportieren", "⬇ Export .m64")) {
            createFile(REQ_M64, "movie.m64", "application/octet-stream") })
        panel.addView(menuItem(L.t("⬆ .m64 laden", "⬆ Load .m64")) { pickFile(REQ_M64_LOAD) })
        panel.addView(menuItem(L.t("🎬 Video exportieren (MP4)", "🎬 Export video (MP4)")) {
            if (!romLoaded) toast(L.t("Erst ROM laden", "Load a ROM first"))
            else if (movie.inputs.isEmpty())
                toast(L.t("Movie ist leer", "Movie is empty"))
            else createFile(REQ_VIDEO, "tas-video.mp4", "video/mp4") })
        panel.addView(menuHeader("SAVESTATES"))
        panel.addView(menuItem(L.t("Slot wählen (1–4)", "Select slot (1–4)")) {
            slot = slot % 4 + 1; updateLabels(); toast("Slot $slot") }
            .also { slotBtn = it })
        panel.addView(menuItem(L.t("💾 Savestate speichern", "💾 Save savestate")) { saveSlot() })
        panel.addView(menuItem(L.t("📥 Savestate laden", "📥 Load savestate")) { loadSlot() })
        panel.addView(menuItem(L.t("↺ Reset (Frame 0)", "↺ Reset (frame 0)")) { pause(); seekTo(0) })
        panel.addView(menuHeader(L.t("EINSTELLUNGEN", "SETTINGS")))
        panel.addView(menuItem(L.t("Geschwindigkeit: 1×", "Speed: 1×")) {
            speedIdx = (speedIdx + 1) % speeds.size; updateLabels()
            speedItem.text = L.t("Geschwindigkeit: ${speeds[speedIdx]}×", "Speed: ${speeds[speedIdx]}×") }
            .also { speedItem = it })
        panel.addView(menuItem(soundLabel()) {
            soundOn = !soundOn
            prefs.edit().putBoolean("sound", soundOn).apply()
            soundItem.text = soundLabel()
            if (!soundOn) flushAudio()
            toast(L.t(if (soundOn) "Ton an" else "Ton aus", if (soundOn) "Sound on" else "Sound off")) }
            .also { soundItem = it })
        lateinit var softwareItem: Button
        fun softwareLabel() = L.t(
            "🛡 Safe/Software-Modus: ${if (softwareMode) "AN (langsam)" else "AUS (HW schnell)"}",
            "🛡 Safe/software mode: ${if (softwareMode) "ON (slow)" else "OFF (HW fast)"}")
        panel.addView(menuItem(softwareLabel()) {
            softwareMode = !softwareMode
            prefs.edit().putBoolean("software", softwareMode).apply()
            softwareItem.text = softwareLabel()
            val f = currentRomFile
            if (f != null && f.exists()) loadRom(f, currentRomName)
            else toast(softwareLabel()) }
            .also { softwareItem = it })
        panel.addView(menuItem(ramLabel()) {
            ramWatch = !ramWatch
            prefs.edit().putBoolean("ram", ramWatch).apply()
            ramItem.text = ramLabel(); refresh() }
            .also { ramItem = it })
        panel.addView(menuItem(L.t("🌐 Sprache: Deutsch", "🌐 Language: English")) {
            L.lang = if (L.isEn) "de" else "en"
            prefs.edit().putString("lang", L.lang).putInt("frame", frame).apply()
            autosave(); recreate() })
        panel.addView(menuItem(L.t("Piano Roll Zoom +", "Piano roll zoom +")) { piano.zoom(1.3f) })
        panel.addView(menuItem(L.t("Piano Roll Zoom −", "Piano roll zoom −")) { piano.zoom(1 / 1.3f) })
        panel.addView(menuHeader("INFO"))
        panel.addView(menuItem(L.t("📋 Log teilen/kopieren", "📋 Share/copy log")) { shareLog() })
        panel.addView(menuItem(L.t("❓ Hilfe", "❓ Help")) { help() })
        panel.addView(menuItem(L.t("ℹ Über", "ℹ About")) { about() })
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(ScrollView(this@MainActivity).apply { addView(panel) },
                LinearLayout.LayoutParams(-1, -1))
        }
    }
    private fun logText(): String {
        val cur = AppLog.tail()
        val prev = runCatching {
            File(filesDir, "n64tas-prev.log").takeIf { it.exists() }?.readText()?.takeLast(20000)
        }.getOrNull()
        val all = listOfNotNull(prev?.let { "--- previous session ---\n$it" },
            cur.ifEmpty { null }).joinToString("\n")
        return all.ifEmpty {
            L.t("Kein Log (noch keine ROM geladen)", "No log yet (no ROM loaded)") }
    }
    /** Core process died: UI is still alive, show the persisted log. */
    private fun onCoreDied() {
        if (loading) return // loadRom shows its own dialog with the log
        playing = false; romLoaded = false; updateLabels()
        if (crashDialogShown) return
        crashDialogShown = true
        showCrashDialog(L.t("Core abgestürzt", "Core crashed"))
    }
    private fun showPreviousCrashDialog(marker: String) {
        AppLog.log("showing previous-load-crash dialog: $marker")
        showCrashDialog(L.t("Letztes ROM-Laden ist abgestürzt",
            "Previous ROM load crashed"), marker)
    }
    private fun showCrashDialog(title: String, extra: String? = null) {
        val tail = AppLog.tailLines(45)
        val msg = (extra?.let { "$it\n\n" } ?: "") +
            L.t("Die App ist noch offen — nur der Core-Prozess ist gestorben. " +
                "Bitte Log kopieren/teilen und schicken:\n\n",
                "The app is still open — only the core process died. " +
                "Please copy/share the log and send it:\n\n") + tail
        AlertDialog.Builder(this).setTitle("💥 $title").setMessage(msg)
            .setPositiveButton("OK") { _, _ ->
                AppLog.clearLoadCrash(); crashDialogShown = false }
            .setNegativeButton(L.t("📋 Log kopieren", "📋 Copy log")) { _, _ ->
                shareLog(); AppLog.clearLoadCrash(); crashDialogShown = false }
            .setNeutralButton(L.t("📤 Log teilen", "📤 Share log")) { _, _ ->
                shareLog(); AppLog.clearLoadCrash(); crashDialogShown = false }
            .setOnCancelListener { AppLog.clearLoadCrash(); crashDialogShown = false }
            .show()
    }
    private fun shareLog() {
        val text = logText()
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("n64tas log", text))
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "N64 TAS log")
            putExtra(Intent.EXTRA_TEXT, text)
        }
        runCatching { startActivity(Intent.createChooser(send, "Log")) }
            .onFailure { toast(L.t("Log in Zwischenablage kopiert", "Log copied to clipboard")) }
    }
    private fun about() = AlertDialog.Builder(this).setTitle("N64 TAS v0.11.0").setMessage(
        L.t("Chimera-artiges TAS-Tool fürs Handy.\n" +
            "Piano Roll, Frame Advance, Savestates, RAM-Watch, Ton, " +
            "Movie JSON, .m64 Import/Export, Video-Export (MP4).\nCore: Mupen64Plus-Next GLES3 (libretro).\n" +
            "ROMs lädst du selbst (eigene .n64/.z64/.v64).\n" +
            "github.com/Frozican/android-n64-tas",
            "Chimera-like TAS tool for your phone.\n" +
            "Piano roll, frame advance, savestates, RAM watch, sound, " +
            "movie JSON, .m64 import/export, video export (MP4).\nCore: Mupen64Plus-Next GLES3 (libretro).\n" +
            "Bring your own ROM (.n64/.z64/.v64).\n" +
            "github.com/Frozican/android-n64-tas")
    ).setPositiveButton("OK", null).show()

    // ---- audio (AudioTrack, stereo int16 from core) ----
    private fun ensureAudio() {
        if (!romLoaded) return
        val rate = Native.audioRate()
        if (audioTrack != null && rate == audioRate) return
        audioTrack?.release(); audioTrack = null; audioRate = rate
        val minBuf = AudioTrack.getMinBufferSize(rate,
            AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return
        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder()
                .setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(minBuf, rate / 5 * 4))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }
    private fun pumpAudio(samples: ShortArray) {
        if (!soundOn || samples.isEmpty()) return
        ensureAudio()
        val t = audioTrack ?: return
        if (t.playState != AudioTrack.PLAYSTATE_PLAYING) t.play()
        t.write(samples, 0, samples.size, AudioTrack.WRITE_NON_BLOCKING)
    }
    private fun pumpAudio() {
        val samples = Native.getAudio()
        if (!soundOn || samples.isEmpty()) return
        ensureAudio()
        val t = audioTrack ?: return
        if (t.playState != AudioTrack.PLAYSTATE_PLAYING) t.play()
        t.write(samples, 0, samples.size, AudioTrack.WRITE_NON_BLOCKING)
    }
    private fun discardAudio() { if (romLoaded) Native.getAudio() }
    private fun flushAudio() {
        discardAudio()
        audioTrack?.let { runCatching { it.pause(); it.flush() } }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    private fun updateLabels() {
        modeBtn.text = if (recordMode) "● REC" else "▶ PLAYBACK"
        speedBtn.text = "${speeds[speedIdx]}×"
        slotBtn.text = L.t("Slot wählen: aktuell $slot", "Select slot: current $slot")
        playBtn.text = if (playing) "⏸ Pause" else "▶ Play"
    }
    private fun help() = AlertDialog.Builder(this)
        .setTitle(L.t("N64 TAS Hilfe", "N64 TAS Help")).setMessage(
        L.t("1. ROM laden (deine eigene .n64/.z64/.v64).\n" +
        "2. REC: mit Gamepad-Buttons + Stick-Pad spielen, Inputs werden pro Frame aufgenommen. " +
        "Stick-Werte landen automatisch in den SX/SY-Spalten der Piano Roll, bleiben beim Loslassen stehen (◎-Button neben dem Pad = Mitte) " +
        "und lassen sich pausiert für den aktuellen Frame einstellen. " +
        "PLAYBACK: Movie-Inputs werden abgespielt.\n" +
        "3. Piano Roll (vertikal): Spalten = Buttons + Stick X/Y (SX/SY antippen = Wert -128..127 einstellen), Zeilen = Frames nach unten. " +
        "Zelle antippen/ziehen = Input setzen/löschen. " +
        "Frame-Nummer links antippen = zu Frame springen (Seek). " +
        "Header/Nummern ziehen = scrollen.\n" +
        "4. Frame › = 1 Frame vor. ‹‹60 = 60 Frames zurück (Rewind). " +
        "Save/Load = Savestate-Slots 1–4 (inkl. Frame+Movie-Stand).\n" +
        "5. Movie JSON speichern/laden, .m64 laden/exportieren (Mupen64; " +
        "Sync in mupen64-rr-lua nicht garantiert).\n" +
        "6. 🎬 Video exportieren: rendert den Movie als MP4 (960×720, 60 fps, mit Ton).\n" +
        "RAM-Anzeige: RDRAM-Größe + erste 16 Bytes (Hex).\n" +
        "☰-Menü oben links: ROM/Movie/Savestates/Einstellungen (Ton, Speed, RAM, Sprache DE/EN).\n" +
        "Core: Mupen64Plus-Next GLES3 (libretro).",
        "1. Load a ROM (your own .n64/.z64/.v64).\n" +
        "2. REC: play with the gamepad buttons + stick pad, inputs are recorded per frame. " +
        "Stick values are written into the SX/SY piano-roll columns automatically, persist on release (◎ button next to the pad = center) " +
        "and can be set for the current frame while paused. " +
        "PLAYBACK: movie inputs are played back.\n" +
        "3. Piano roll (vertical): columns = buttons + stick X/Y (tap SX/SY = set value -128..127), rows = frames going down. " +
        "Tap/drag a cell = set/clear input. " +
        "Tap a frame number on the left = seek to that frame. " +
        "Drag header/numbers = scroll.\n" +
        "4. Frame › = advance 1 frame. ‹‹60 = rewind 60 frames. " +
        "Save/load = savestate slots 1–4 (including frame + movie).\n" +
        "5. Save/load movie JSON, load/export .m64 (Mupen64; " +
        "sync in mupen64-rr-lua is not guaranteed).\n" +
        "6. 🎬 Export video: renders the movie as MP4 (960×720, 60 fps, with sound).\n" +
        "RAM display: RDRAM size + first 16 bytes (hex).\n" +
        "☰ menu top left: ROM/movie/savestates/settings (sound, speed, RAM, language DE/EN).\n" +
        "Core: Mupen64Plus-Next GLES3 (libretro).")
    ).setPositiveButton("OK", null).show()

    // ---- emulation core glue ----
    private fun corePath(name: String = "libcore_mupen64plus_next_gles3.so"): String =
        File(applicationInfo.nativeLibraryDir, name).absolutePath
    /** v0.8: if Mupen64Plus-Next dies on this device, auto-try Parallel N64. */
    private fun coreCandidates(): List<String> = listOf(
        "libcore_mupen64plus_next_gles3.so", "libcore_parallel_n64.so"
    ).map { corePath(it) }.filter { File(it).exists() }
    /** Normalise any N64 ROM byte order to big-endian z64.
     * z64 = 80 37 12 40, v64 = 37 80 40 12 (16-bit swapped),
     * n64 = 40 12 37 80 (32-bit reversed). The file extension often lies
     * (Frozi's SM64 JP is v64 data in a .n64 file) — trust the magic. */
    private fun normalizeRom(bytes: ByteArray): ByteArray? {
        if (bytes.size < 1024 * 1024) return null
        val b = bytes.copyOf()
        fun u(i: Int) = b[i].toInt() and 0xFF
        when {
            u(0) == 0x80 && u(1) == 0x37 && u(2) == 0x12 && u(3) == 0x40 -> return b
            u(0) == 0x37 && u(1) == 0x80 && u(2) == 0x40 && u(3) == 0x12 -> {
                var i = 0
                while (i + 1 < b.size) { val t = b[i]; b[i] = b[i + 1]; b[i + 1] = t; i += 2 }
                return b
            }
            u(0) == 0x40 && u(1) == 0x12 && u(2) == 0x37 && u(3) == 0x80 -> {
                var i = 0
                while (i + 3 < b.size) {
                    val t0 = b[i]; val t1 = b[i + 1]
                    b[i] = b[i + 3]; b[i + 1] = b[i + 2]; b[i + 2] = t1; b[i + 3] = t0; i += 4
                }
                return b
            }
            else -> return null
        }
    }
    private fun romError(title: String, msg: String) {
        AlertDialog.Builder(this).setTitle(title).setMessage(msg)
            .setPositiveButton("OK", null)
            .setNegativeButton(L.t("📋 Log kopieren", "📋 Copy log")) { _, _ -> shareLog() }
            .setNeutralButton(L.t("🛡 Safe-Modus an", "🛡 Enable safe mode")) { _, _ ->
                if (!softwareMode) {
                    softwareMode = true
                    getSharedPreferences("settings", MODE_PRIVATE).edit()
                        .putBoolean("software", true).apply()
                    val f = currentRomFile
                    if (f != null && f.exists()) loadRom(f, currentRomName)
                }
            }.show()
    }
    private fun loadRom(file: File, name: String) {
        if (loading) return
        pause()
        loading = true; crashDialogShown = false
        // Durable marker BEFORE touching the core: if the process dies
        // during load, the next start shows the log instead of silence.
        AppLog.markLoadStart("rom=$name software=$softwareMode file=${file.name}")
        val progress = ProgressDialog(this).apply {
            setMessage(L.t("ROM wird geladen… (Core läuft in eigenem Prozess)",
                "Loading ROM… (core runs in its own process)"))
            setCancelable(false); show()
        }
        Thread {
            var failure: Pair<String, String>? = null
            var died = false
            try {
                failure = loadRomInner(file, name)
                died = Native.coreDied
            } catch (t: Throwable) {
                AppLog.log("loadRom exception: $t")
                failure = L.t("ROM laden fehlgeschlagen", "Failed to load ROM") to t.toString()
                died = Native.coreDied
            }
            runOnUiThread {
                runCatching { progress.dismiss() }
                loading = false
                when {
                    died -> {
                        // Core process crashed, UI survived: show log NOW.
                        romLoaded = false; playing = false; updateLabels()
                        AppLog.log("core died during load; showing crash dialog")
                        crashDialogShown = true
                        showCrashDialog(L.t("Core beim ROM-Laden abgestürzt",
                            "Core crashed while loading ROM"))
                        // marker cleared by dialog buttons
                    }
                    failure != null -> {
                        AppLog.markLoadDone("failed: ${failure.first}")
                        romLoaded = false
                        romError(failure.first, failure.second)
                    }
                    else -> {
                        AppLog.markLoadDone("ok rom=$name software=$softwareMode")
                        toast(L.t("ROM geladen: $name" +
                            if (softwareMode) " (Safe-Modus)" else " (HW-Modus)",
                            "ROM loaded: $name" +
                            if (softwareMode) " (safe mode)" else " (HW mode)"))
                        refresh()
                    }
                }
            }
        }.start()
    }
    /** Background thread. Returns null on success, (title,msg) on failure. */
    private fun loadRomInner(file: File, name: String): Pair<String, String>? {
        Native.resetDeathCap() // explicit user load may retry after cap
        if (!Native.ensureLoadedAfterDeath()) {
            return L.t("Core-Prozess startet nicht", "Core process failed to start") to
                (Native.loadError ?: "?")
        }
        if (coreCandidates().isEmpty()) {
            return L.t("Core fehlt", "Core missing") to corePath()
        }
        val normalized = runCatching { normalizeRom(file.readBytes()) }.getOrNull()
        if (normalized == null) {
            val head = runCatching { file.readBytes().take(4)
                .joinToString(" ") { "%02X".format(it.toInt() and 0xFF) } }.getOrDefault("?")
            return L.t("Keine gültige N64-ROM", "Not a valid N64 ROM") to
                L.t("Header: $head\nErwartet z64/v64/n64-Magic. Ist die Datei eine N64-ROM (.z64/.v64/.n64)?",
                    "Header: $head\nExpected z64/v64/n64 magic. Is this an N64 ROM (.z64/.v64/.n64)?")
        }
        val z64 = File(filesDir, "rom.z64")
        if (file.absolutePath != z64.absolutePath) z64.writeBytes(normalized)
        currentRomFile = z64; currentRomName = name
        File(filesDir, "save").mkdirs()
        var ok = false
        // HW first (fast); if HW init/load fails OR the core dies during
        // the preview frames, auto-retry the same core in safe mode in a
        // fresh :core process, then the fallback core. Safe mode stays a
        // fallback, never the default (v0.11).
        val modes = if (softwareMode) listOf(true) else listOf(false, true)
        outer@ for (candidate in coreCandidates()) {
            for (mode in modes) {
                AppLog.log("trying core $candidate software=$mode")
                if (Native.coreDied) Native.ensureLoadedAfterDeath()
                ok = Native.init(candidate, z64.absolutePath, filesDir.absolutePath, mode)
                if (ok) {
                    // Preview: 2 frames, reset, frame 0. A HW crash here
                    // must fall back to safe mode, not just show a dialog.
                    Native.runFrames(intArrayOf(movie.get(0), movie.get(0)), false)
                    Native.reset()
                    Native.runFrames(intArrayOf(movie.get(0)), false)
                    if (Native.coreDied) {
                        AppLog.log("core died in preview candidate=$candidate software=$mode")
                        ok = false
                    }
                }
                if (ok) {
                    if (mode != softwareMode) {
                        softwareMode = mode
                        getSharedPreferences("settings", MODE_PRIVATE).edit()
                            .putBoolean("software", mode).apply()
                        AppLog.log("auto-fallback: softwareMode=$mode")
                    }
                    AppLog.log("core OK: $candidate software=$mode")
                    break@outer
                }
                val step = runCatching { File(filesDir, "last_step.txt").readText() }.getOrDefault("?")
                AppLog.log("core FAILED/died: $candidate software=$mode died=${Native.coreDied} last_step=$step err=${Native.lastError()}")
                if (Native.coreDied) Native.ensureLoadedAfterDeath()
            }
        }
        if (!ok) {
            return L.t("ROM laden fehlgeschlagen", "Failed to load ROM") to
                (Native.lastError() + "\n\n" + L.t(
                    "Tipp: Safe/Software-Modus im ☰-Menü einschalten und erneut laden. Log: ☰ → 📋 Log teilen/kopieren",
                    "Tip: enable Safe/software mode in the ☰ menu and load again. Log: ☰ → 📋 Share/copy log"))
        }
        romLoaded = true; movie.romName = name; frame = 0
        snapshots.clear(); fpsEma = 0.0; cachedRamText = ""
        // Preview frames already ran inside the candidate loop above
        // (so a HW death there could fall back to safe mode).
        Native.nativeLog("load ok, preview frame shown, frame=0 software=$softwareMode")
        runOnUiThread { audioTrack?.release(); audioTrack = null; audioRate = 0 }
        discardAudio()
        return null
    }
    private fun snapshotAt(f: Int) {
        // State is ~16.8 MB: core writes it to a file, UI keeps the path.
        val path = File(filesDir, "snap-$f.state").absolutePath
        if (Native.serializeToFile(path)) snapshots[f] = path
        while (snapshots.size > 3) {
            val k = snapshots.keys.first()
            runCatching { File(snapshots[k]!!).delete() }
            snapshots.remove(k)
        }
    }
    /** Stick pad moved: value persists and is recorded into the piano roll.
     * While paused it edits the current frame's SX/SY immediately; during
     * REC playback stepFrame() writes it into every frame. During PLAYBACK
     * playback it never overwrites movie inputs. */
    private fun onLiveStick(x: Int, y: Int) {
        liveStickX = x; liveStickY = y
        if (!playing) {
            if (frame < movie.inputs.size) movie.setStick(frame, x, y)
            else movie.set(frame, Movie.pack(liveButtons, x, y))
            snapshots.keys.removeAll { it > frame }
            autosave()
        }
        if (::piano.isInitialized) { piano.currentFrame = frame; piano.invalidate() }
    }
    /** Show the current frame's stick values on the pad (seek/pause/edit). */
    private fun syncStickPad() {
        liveStickX = movie.stickX(frame); liveStickY = movie.stickY(frame)
        if (::stickPad.isInitialized) stickPad.setPosition(liveStickX, liveStickY)
    }
    private fun stepFrame() {
        if (!romLoaded) return
        if (frame > 0 && frame % SNAPSHOT_EVERY == 0 && !snapshots.containsKey(frame)) snapshotAt(frame)
        if (recordMode) movie.set(frame, Movie.pack(liveButtons, liveStickX, liveStickY))
        val result = Native.runFrames(intArrayOf(movie.get(frame)), ramWatch)
        frame++
        if (result != null) { pumpAudio(result.audio); refreshLite(result, forcePiano = true) }
    }
    private fun seekTo(target: Int) {
        if (!romLoaded) return
        val base = snapshots.keys.lastOrNull { it <= target }
        if (base != null && Native.unserializeFromFile(snapshots[base]!!)) frame = base
        else { Native.reset(); frame = 0 }
        // Batched replay: chunks of 240 frames per Binder transaction
        // (was one transaction per frame — seeking was a slideshow too).
        while (frame < target) {
            if (frame > 0 && frame % SNAPSHOT_EVERY == 0 && !snapshots.containsKey(frame))
                snapshotAt(frame)
            val toBoundary = SNAPSHOT_EVERY - (frame % SNAPSHOT_EVERY)
            val n = minOf(240, target - frame, toBoundary)
            val packed = IntArray(n) { movie.get(frame + it) }
            if (Native.runFrames(packed, false) == null) break
            frame += n
        }
        discardAudio(); flushAudio()
        syncStickPad(); refresh()
    }
    private fun togglePlay() {
        if (!romLoaded) { toast(L.t("Erst ROM laden", "Load a ROM first")); return }
        if (!playing && recordMode && frame < movie.inputs.size) {
            // Protect existing inputs: Play over already-recorded frames is
            // playback, not rerecording. REC can be re-enabled explicitly
            // during playback if overwriting is really intended.
            recordMode = false
            toast(L.t("PLAYBACK: Inputs bleiben erhalten", "PLAYBACK: inputs are kept"))
        }
        playing = !playing; lastTick = 0; accumulator = 0.0
        if (playing) {
            if (playThread == null) playThread = Thread { playLoop() }.apply {
                isDaemon = true; name = "n64tas-play"; start()
            }
        } else autosave()
        updateLabels()
    }
    private fun pause() {
        if (playing) { playing = false; updateLabels(); autosave() }
        flushAudio()
    }
    override fun onPause() { super.onPause(); pause() }
    override fun onDestroy() { audioTrack?.release(); audioTrack = null; super.onDestroy() }

    /** Playback refresh from a batch result: no extra Binder calls.
     * Piano roll redraws at ~10 fps while playing (full redraw per frame
     * was pure UI cost); game view + info update every tick. */
    private fun refreshLite(result: Native.BatchResult, forcePiano: Boolean = false) {
        if (result.pixels.size == result.w * result.h && result.w > 0) {
            val bmp = game.bitmap?.takeIf { it.width == result.w && it.height == result.h }
                ?: Bitmap.createBitmap(result.w, result.h, Bitmap.Config.ARGB_8888)
            bmp.setPixels(result.pixels, 0, result.w, 0, 0, result.w, result.h)
            game.bitmap = bmp
        }
        if (result.ram != null) {
            cachedRamText = "\nRDRAM ${result.ramSize / 1048576} MB  " +
                result.ram.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
        }
        val curBtn = if (recordMode) liveButtons else movie.buttons(frame)
        val curSx = if (recordMode) liveStickX else movie.stickX(frame)
        val curSy = if (recordMode) liveStickY else movie.stickY(frame)
        val fpsText = if (playing && fpsEma > 0) "  ${fpsEma.toInt()} fps" else ""
        info.text = "Frame $frame / ${movie.inputs.size}  " +
            "${if (recordMode) "REC" else "PLAY"}  ${inputToString(curBtn)}  Stick($curSx,$curSy)$fpsText" +
            if (ramWatch) cachedRamText else ""
        piano.setCurrentFrameQuiet(frame)
        val nowMs = System.currentTimeMillis()
        if (forcePiano || !playing || nowMs - lastPianoDrawMs > 100) {
            lastPianoDrawMs = nowMs; piano.invalidate()
        }
        if (!recordMode && ::stickPad.isInitialized)
            stickPad.setPosition(movie.stickX(frame), movie.stickY(frame))
        game.invalidate()
    }

    private fun refresh() {
        if (romLoaded) {
            val (w, h, pixels) = Native.frameSnapshot()
            val ram = if (ramWatch) Native.readRam(0, 16) else null
            refreshLite(Native.BatchResult(w, h, pixels, ShortArray(0),
                ram, if (ramWatch) Native.ramSize() else 0), forcePiano = true)
            return
        }
        piano.currentFrame = frame
        game.invalidate(); piano.invalidate()
    }

    // ---- savestate slots ----
    private fun saveSlot() {
        if (!romLoaded) return
        val state = Native.serialize() ?: run { toast(L.t("Serialize fehlgeschlagen", "Serialize failed")); return }
        File(filesDir, "slot$slot.state").writeBytes(state)
        File(filesDir, "slot$slot.meta").writeText("$frame\n${movie.toJson()}")
        toast(L.t("Slot $slot gespeichert (Frame $frame)", "Slot $slot saved (frame $frame)"))
    }
    private fun loadSlot() {
        val sf = File(filesDir, "slot$slot.state"); val mf = File(filesDir, "slot$slot.meta")
        if (!sf.exists()) { toast(L.t("Slot $slot leer", "Slot $slot is empty")); return }
        pause()
        if (Native.unserialize(sf.readBytes())) {
            val lines = mf.readText().split("\n", limit = 2)
            frame = lines[0].toIntOrNull() ?: 0
            if (lines.size > 1) runCatching { movie.loadJson(lines[1]) }
            snapshots.keys.removeAll { it > frame }; snapshotAt(frame)
            toast(L.t("Slot $slot geladen (Frame $frame)", "Slot $slot loaded (frame $frame)")); refresh()
        } else toast(L.t("Load fehlgeschlagen", "Load failed"))
    }
    private fun autosave() {
        runCatching { File(filesDir, "autosave.json").writeText(movie.toJson()) }
    }

    // ---- file picker (SAF) ----
    private fun pickFile(req: Int) {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
        }, req)
    }
    private fun createFile(req: Int, name: String, mime: String) {
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = mime
            putExtra(Intent.EXTRA_TITLE, name)
        }, req)
    }
    @Deprecated("SAF")
    override fun onActivityResult(req: Int, result: Int, data: Intent?) {
        super.onActivityResult(req, result, data)
        val uri: Uri = data?.data ?: return
        if (result != RESULT_OK) return
        runCatching {
            when (req) {
                REQ_ROM -> {
                    val bytes = contentResolver.openInputStream(uri)!!.readBytes()
                    val name = uri.lastPathSegment?.substringAfterLast('/') ?: "rom.z64"
                    val ext = name.substringAfterLast('.', "z64").lowercase()
                        .takeIf { it in listOf("z64", "v64", "n64") } ?: "z64"
                    val f = File(cacheDir, "picked.$ext"); f.writeBytes(bytes)
                    loadRom(f, name)
                }
                REQ_MOVIE_LOAD -> {
                    val text = contentResolver.openInputStream(uri)!!.bufferedReader().readText()
                    pause(); movie.loadJson(text); snapshots.keys.removeAll { it > 0 }
                    seekTo(0); toast(L.t("Movie geladen: ${movie.inputs.size} Frames", "Movie loaded: ${movie.inputs.size} frames"))
                }
                REQ_MOVIE_SAVE -> contentResolver.openOutputStream(uri)!!.use {
                    it.write(movie.toJson().toByteArray()) }
                REQ_M64 -> contentResolver.openOutputStream(uri)!!.use { it.write(movie.toM64()) }
                REQ_M64_LOAD -> {
                    val bytes = contentResolver.openInputStream(uri)!!.readBytes()
                    pause(); movie.loadM64(bytes); snapshots.keys.removeAll { it > 0 }
                    seekTo(0)
                    toast(L.t(".m64 geladen: ${movie.inputs.size} Frames",
                        ".m64 loaded: ${movie.inputs.size} frames"))
                }
                REQ_VIDEO -> { exportVideo(uri); return }
            }
        }.onFailure { toast(L.t("Fehler: ${it.message}", "Error: ${it.message}")) }
        refresh()
    }
    // ---- video export (background, cancelable, progress dialog) ----
    private fun exportVideo(uri: Uri) {
        pause()
        val savedState = Native.serialize()
        val savedFrame = frame
        val tmp = File(cacheDir, "export.mp4")
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = movie.inputs.size; setPadding(48, 32, 48, 8)
        }
        val label = TextView(this).apply { setPadding(48, 8, 48, 24) }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; addView(progress); addView(label)
        }
        lateinit var exporter: VideoExporter
        val dialog = AlertDialog.Builder(this)
            .setTitle(L.t("🎬 Video rendern…", "🎬 Rendering video…"))
            .setView(container).setCancelable(false)
            .setNegativeButton(L.t("Abbrechen", "Cancel")) { _, _ -> exporter.cancelled.set(true) }
            .show()
        exporter = VideoExporter(movie, tmp) { done, total ->
            runOnUiThread {
                progress.progress = done
                label.text = L.t("Frame $done / $total", "Frame $done / $total")
            }
        }
        Thread {
            var ok = false; var error: String? = null
            try {
                Native.reset()
                discardAudio()
                ok = exporter.export()
                if (ok) contentResolver.openOutputStream(uri)!!.use { out ->
                    tmp.inputStream().use { it.copyTo(out) }
                }
            } catch (e: Exception) { error = e.message }
            tmp.delete()
            runOnUiThread {
                dialog.dismiss()
                if (savedState != null) Native.unserialize(savedState)
                frame = savedFrame; discardAudio(); flushAudio(); refresh()
                toast(when {
                    ok -> L.t("🎬 Video exportiert", "🎬 Video exported")
                    exporter.cancelled.get() -> L.t("Export abgebrochen", "Export cancelled")
                    else -> L.t("Export fehlgeschlagen: $error", "Export failed: $error")
                })
            }
        }.start()
    }

    private fun editStick(f: Int, axis: Int) {
        pause()
        val cur = if (axis == 0) movie.stickX(f) else movie.stickY(f)
        val seek = android.widget.SeekBar(this).apply {
            max = 255; progress = cur + 128; setPadding(48, 32, 48, 8)
        }
        val label = TextView(this).apply {
            setPadding(48, 8, 48, 24); text = "${if (axis == 0) "Stick X" else "Stick Y"}: $cur"
        }
        seek.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: android.widget.SeekBar?, pr: Int, fromUser: Boolean) {
                label.text = "${if (axis == 0) "Stick X" else "Stick Y"}: ${pr - 128}"
            }
            override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {}
        })
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; addView(seek); addView(label)
        }
        AlertDialog.Builder(this)
            .setTitle("Frame $f — ${if (axis == 0) "Stick X" else "Stick Y"}")
            .setView(container)
            .setPositiveButton("OK") { _, _ ->
                val v = seek.progress - 128
                if (axis == 0) movie.setStick(f, v, movie.stickY(f))
                else movie.setStick(f, movie.stickX(f), v)
                snapshots.keys.removeAll { it > f }
                if (f == frame) syncStickPad()
                autosave(); refresh()
            }
            .setNeutralButton("0") { _, _ ->
                if (axis == 0) movie.setStick(f, 0, movie.stickY(f))
                else movie.setStick(f, movie.stickX(f), 0)
                snapshots.keys.removeAll { it > f }
                if (f == frame) syncStickPad()
                autosave(); refresh()
            }
            .setNegativeButton(L.t("Abbrechen", "Cancel"), null)
            .show()
    }

    companion object {
        const val REQ_ROM = 1; const val REQ_MOVIE_LOAD = 2
        const val REQ_MOVIE_SAVE = 3; const val REQ_M64 = 4
        const val REQ_M64_LOAD = 5; const val REQ_VIDEO = 6
        const val SNAPSHOT_EVERY = 1800 // frames; state ~16.8 MB, seek replays batched
    }
}
