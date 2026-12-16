# Android N64 TAS 🍄

A Chimera-like TAS tool for your phone: load an N64 ROM, play frame by
frame, edit inputs (buttons + analog stick) in a piano roll, and save
your movie. Sister project of
[android-snes-tas](https://github.com/Frozican/android-snes-tas).

## Features (v0.11)
- Load a ROM via file picker (your own `.n64`/`.z64`/`.v64`, copied internally).
  Byte order is detected from the ROM magic (not the extension — a `.n64`
  file can contain v64 data) and normalised to z64 before loading
- **Two cores**: Mupen64Plus-Next GLES3 first; if it dies/fails on your
  device, **Parallel N64** is tried automatically as fallback (v0.8)
- v0.10: fixed Binder reply format (missing writeNoException header made every core transaction fail, e.g. PING read the pid as an exception code)
- v0.9: fixed SIGSYS death loop (raw syscall number was kexec_load on arm64); core-service restart backoff/cap
- **Core runs in its own process (`:core`)** since v0.7: a native crash
  during ROM load kills only the core process, the app stays open and
  shows the log in a dialog (copy/share) instead of closing silently
- **Hardware mode is the default** (v0.11): GLideN64 + dynarec + HLE RSP
  + audio at 320×240, with batched core transactions (one Binder call per
  tick for run+frame+audio+RAM), background playback thread, throttled
  piano-roll redraw and an fps counter in the info line. Safe/software
  mode (Angrylion multi-threaded + cxd4 + cached interpreter) is only the
  automatic fallback if HW init/load fails or the core dies, and can be
  forced in the ☰ menu
- **Crash-proof log** (☰ → 📋 Share/copy log): every line is flushed and
  fsynced to `n64tas.log`, a native signal handler records the fatal
  signal, and a durable load marker makes the next app start show the log
  tail if the previous load died
- Play/pause, frame advance, rewind (−60 frames), reset/seek
- Speed 0.25× / 0.5× / 1× / 2× / 4×
- REC mode (on-screen gamepad + analog stick pad, inputs recorded per
  frame) and PLAYBACK mode (plays the movie back; Play never
  overwrites inputs). Stick-pad values are written into the SX/SY
  piano-roll columns automatically, persist when you let go
  (◎ button next to the pad centers it), and moving the pad while paused
  edits the current frame's SX/SY — no manual per-frame slider work
- **Piano roll** (vertical, portrait): columns = 14 buttons
  (A B Z Start L R C↑ C↓ C← C→ D↑ D↓ D← D→) plus stick X/Y columns
  (SX/SY — tap a cell to set the value −128..127 with a slider),
  rows = frames going down. Tap/drag a cell to set/clear an input,
  tap a frame number to seek, drag the header/numbers to scroll,
  zoom +/−, playhead follows playback
- Savestates: 4 slots (state + frame + movie), plus automatic
  snapshots every 1800 frames (state files, not UI memory) for seek/rewind
- Input display (buttons + stick) + RAM watch (RDRAM size + first
  16 bytes as hex)
- Save/load movies as JSON
- **Import and export Mupen64 `.m64`** movies (controller 1; sync in
  mupen64-rr-lua is **not guaranteed** because controller-poll vs
  VI-frame timing can differ)
- **Video export**: render the movie to MP4 (H.264 + AAC, 960×720,
  60 fps, nearest-neighbor upscale, with sound), in the background
  with progress bar and cancel button
- ☰ hamburger menu (drawer): ROM/movie/savestates/settings
- Sound (AudioTrack, toggle in menu), app icon
- **Language switch German/English** in the menu settings (persistent,
  default German)
- Movie autosave; startup never auto-loads a ROM (no crash loops)

## Limitations
- 1 controller only, NTSC assumption (60 fps)
- Core: Mupen64Plus-Next GLES3 (libretro, arm64-v8a + x86_64),
  custom JNI frontend with EGL hardware rendering + frame readback.
  Performance depends on the phone; GLideN64 at 320×240.
- No Lua, no TAS search — you TAS yourself 😉

## Building
First run `./fetch-core.sh` (downloads the Mupen64Plus-Next core),
then open the project in Android Studio and run it. Or use Gradle:
`gradle assembleDebug` (generate the wrapper once with `gradle wrapper`
if it is missing).

CI builds the APK via GitHub Actions on every push to `main` and
publishes it as a release automatically.

## Movie format (JSON)
```json
{"format":"android-n64-tas","version":1,"rom":"game.n64",
 "buttons":["A","B","Z","Start","L","R","C↑","C↓","C←","C→","D↑","D↓","D←","D→"],
 "inputs":[16384,16384,16512]}
```
`inputs[i]` is the packed input for frame `i`: bits 0–13 = buttons
(bit `j` is `buttons[j]`), bits 14–21 = stick X + 128,
bits 22–29 = stick Y + 128 (stick range −128..127, Y up-positive).

## License / Credits
Own code: MIT. Mupen64Plus-Next core: GPLv2, see
https://github.com/libretro/mupen64plus-libretro-nx
No ROMs included — bring your own.
