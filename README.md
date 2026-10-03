# GroqBot for Android

An in-app chat bot (Groq, OpenAI-compatible tool-calling) that can be taught new phone
automations by demonstration and re-run them later on command.

## How it works

- **Teach**: tell the bot "teach me a macro called X" in the chat. It calls `start_recording`,
  then you go perform the taps/typing yourself in whatever app you mean. Come back and say
  "stop" — the bot calls `stop_recording` and saves the recorded taps/long-presses/text entry as
  a named macro (`GroqAccessibilityService` captures these via `AccessibilityEvent`s while
  recording is active, system-wide, using `AccessibilityService.canRetrieveWindowContent`).
- **Run**: ask for it by name (or a close paraphrase) later — the bot calls `run_macro`, which
  replays the saved steps via `dispatchGesture` (taps/long-taps) and `ACTION_SET_TEXT` (typed
  text), with the original inter-step timing preserved.
- Macros persist as plain JSON in app-private storage (`macros.json`), no backend required.
- The bot only ever replays what was actually recorded — it never invents steps.

## Setup

1. Install the APK, open GroqBot.
2. Pick a provider (**Groq** or **MiniMax** — both speak the same OpenAI-style tool-calling
   shape, only base URL/model differ), paste that provider's API key, tap **Save**. Each
   provider's key is stored separately, so switching back and forth doesn't lose either one.
   MiniMax defaults to the global `api.minimax.io` endpoint and `MiniMax-Text-01` — if your key
   is mainland (`api.minimaxi.com`) or you want a different model, edit the constants in
   `settings/AppPrefs.kt`.
3. Tap **Enable accessibility**, find GroqBot in the list, turn it on. (Required — this is what
   lets the app record/replay taps outside its own window.)
4. Chat away: `teach me a macro called open camera`, do the taps, `stop`, then later `open camera`.

## Build

Built from **Termux directly** (not the Ubuntu proot), because the AGP-bundled AAPT2 binary is
x86_64 Linux and won't run here (under proot it hangs on daemon startup instead of erring
cleanly). Fix: use Termux's own `aapt2` package (aarch64-native) via
`android.aapt2FromMavenOverride`, and Termux's own JDK 21 (`java-17-openjdk` here is a stale/
partial install — use 21). The Android SDK itself still lives inside the Ubuntu proot container
and is reached by plain path (`local.properties` → `sdk.dir`), same trick the Godot Android build
skill uses.

```bash
export JAVA_HOME=/data/data/com.termux/files/usr/lib/jvm/java-21-openjdk
export PATH="$JAVA_HOME/bin:$PATH"
cd ~/projects/groqbot-android
gradle assembleDebug -Pandroid.aapt2FromMavenOverride=/data/data/com.termux/files/usr/bin/aapt2
```

Output: `app/build/outputs/apk/debug/app-debug.apk`.

## Local (offline) screen understanding

`find_and_tap` (locate + tap a described element) and `read_screen` (describe/answer questions
about it) default to Moondream's cloud API. `moondream-server/` runs the same model fully
on-device instead — no API key, no network round-trip. See `moondream-server/README.md`; once
running, set the **Moondream endpoint** field in-app to `http://127.0.0.1:3475`.

## Notes / limitations

- Coordinate-based replay — a macro recorded on this phone's screen may not line up if replayed
  on a very differently-sized display.
- Recording captures clicks, long-clicks, text-field changes, and scrolls (as an approximated
  swipe: direction/magnitude come from `TYPE_VIEW_SCROLLED`'s delta, not the real finger path).
  Requires API 28+ for the delta fields (min SDK is already 26 — below 28 scrolls are silently
  skipped). Back/home aren't captured as gestures, but are available as `global` macro steps.
- No wake word / background listening — the bot only acts when you're actively chatting with it
  in-app.
