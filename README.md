# GroqBot for Android

**Teach-by-demonstration Android automation and screen-reading assistant — record phone macros once, replay them via natural-language chat, and target UI elements on-device without root or ADB.**

[![Android](https://img.shields.io/badge/Android-8.0%2B%20(API%2026%2B)-3DDC84?logo=android&logoColor=white)](https://github.com/Osaka-Research/groqbot-android/releases)
[![Kotlin](https://img.shields.io/badge/Kotlin-1.9-7F52FF?logo=kotlin&logoColor=white)](app/build.gradle.kts)
[![Release](https://img.shields.io/github/v/release/Osaka-Research/groqbot-android)](https://github.com/Osaka-Research/groqbot-android/releases)
[![Stars](https://img.shields.io/github/stars/Osaka-Research/groqbot-android?style=flat)](https://github.com/Osaka-Research/groqbot-android/stargazers)

```mermaid
flowchart LR
    U["User (Chat / Floating Overlay)"] --> A["MainActivity / FloatingButtonService"]
    A -->|"OpenAI-style tool calls"| L["LlmClient (Groq / MiniMax)"]
    L -->|"run_macro / start_recording / global_action"| S["GroqAccessibilityService"]
    L -->|"read_screen / find_and_tap"| M["MoondreamClient / Vision LLM"]
    M -->|"Cloud HTTPS"| MC["api.moondream.ai/v1"]
    M -->|"Offline Loopback (127.0.0.1:3475)"| ML["moondream-server (Termux ONNX 0.5B)"]
    S -->|"AccessibilityEvent + dispatchGesture"| D["Target Android Apps"]
    S <-->|"JSON persistence"| J["macros.json (app-private)"]
```

[Quick Start](#quick-start) · [Why GroqBot](#why-groqbot) · [Features](#features) · [How It Works](#how-it-works) · [Tools & Configuration](#tools--configuration) · [Offline Vision](#offline-vision-moondream-server)

---

## Why GroqBot

Most Android automation either breaks when apps update or requires brittle coordinate scripts and a PC over ADB. GroqBot records real touches directly through Android's Accessibility Service, pairs deterministic macro replay with vision-based screen reading when layouts change, and runs straight on the phone.

| Capability | GroqBot | Traditional Macro Apps | Cloud-Only Phone Agents |
| :--- | :--- | :--- | :--- |
| **Root / ADB required** | None (Accessibility + Overlay) | Often requires ADB or root | Usually requires ADB / PC tether |
| **Macro creation** | Perform once in-app, replay by chat name | Manual step-by-step UI builders | Re-prompted from scratch every run |
| **Vision targeting** | Optional (`read_screen` & `find_and_tap`) | None | Required for every step |
| **Offline vision option** | Included (`moondream-server/` on Termux) | N/A | Cloud API required |
| **Macro storage** | Local `macros.json` in app-private storage | App-specific databases | Cloud servers |

---

## Features

- **Teach by Demonstration**: Tell the chat `"teach me a macro called X"` or tap **● Record macro**, perform taps, long-presses, text entry, and scrolls (API 28+) in any app, then stop. Steps and inter-step delays persist in `macros.json`.
- **Natural-Language & One-Tap Replay**: Trigger saved macros in chat by name or paraphrase (`run_macro`), or launch them from the **Macros** dialog. Ships 4 screen-size-independent macros out of the box (`go home`, `go back`, `recent apps`, `show notifications`).
- **Dual LLM Provider Support**: Switch between **Groq** (`llama-3.3-70b-versatile`) and **MiniMax** (`MiniMax-M3`) via a single OpenAI-compatible tool-calling client (`LlmClient.kt`), with separate saved API keys per provider.
- **Vision Screen Reading & Tap Targeting (Android 11+)**: Ask what is on screen (`read_screen`) or tap an unrecorded button by description (`find_and_tap`) using Moondream's `/point` endpoint or your provider's vision model.
- **Floating Screen-Read & Live Tracker Overlay**: Run `FloatingButtonService` over any app to tap-to-describe the current screen (shown in a floating panel and notification) or track an element in real time with a green bounding box (`BoxOverlayView`).
- **Zero-Key Offline Vision Server**: Run `moondream-server/` in Termux (`127.0.0.1:3475`) to execute Moondream 0.5B (`int8` ONNX) locally on the phone with no cloud API key or network round-trip.

---

## Quick Start

### 1. Install or Build the APK

Download the prebuilt APK from [GitHub Releases](https://github.com/Osaka-Research/groqbot-android/releases), or build from source:

```bash
git clone https://github.com/Osaka-Research/groqbot-android.git
cd groqbot-android
```

**On Termux (aarch64 Android)** — uses Termux's native `aapt2` and JDK 21 (the AGP-bundled `aapt2` binary is x86_64):

```bash
export JAVA_HOME=/data/data/com.termux/files/usr/lib/jvm/java-21-openjdk
export PATH="$JAVA_HOME/bin:$PATH"
gradle assembleDebug -Pandroid.aapt2FromMavenOverride=/data/data/com.termux/files/usr/bin/aapt2
```

**On desktop Linux / macOS** (with `sdk.dir` set in `local.properties` and Gradle installed):

```bash
gradle assembleDebug
```

Output APK: `app/build/outputs/apk/debug/app-debug.apk`.

### 2. Configure Provider & Permissions

1. Open **GroqBot**, pick **Groq** or **MiniMax**, paste your API key, and tap **Save**.
2. Tap **Enable accessibility**, locate **GroqBot** in Android Accessibility Settings, and enable it.
3. *(Optional)* For `find_and_tap`, paste a Moondream API key or set **Moondream endpoint** to `http://127.0.0.1:3475` for the local server.

### 3. Teach, Replay, or Read the Screen

In the chat box, try:

```text
teach me a macro called open camera
```

Switch to your home screen, open the camera, return to GroqBot, and send `stop`. Next time, type `open camera` (or tap **👁 Screen-read overlay** to inspect apps from a floating button).

---

## How It Works

1. **Tool Loop (`MainActivity.kt`)**: User messages are sent to `LlmClient` with 10 JSON function definitions (up to 12 tool-calling rounds per turn).
2. **Macro Capture (`GroqAccessibilityService.kt`)**: While recording is active, `onAccessibilityEvent` listens system-wide (ignoring GroqBot's own package) for `TYPE_VIEW_CLICKED`, `TYPE_VIEW_LONG_CLICKED`, `TYPE_VIEW_TEXT_CHANGED`, and debounced `TYPE_VIEW_SCROLLED` events, recording screen coordinates and timing deltas.
3. **Deterministic Replay**: Running a macro backgrounds GroqBot (`moveTaskToBack(true)`), waits `700ms` for the target app to surface, dispatches strokes via `dispatchGesture` and text via `ACTION_SET_TEXT`, then brings GroqBot back to the foreground.
4. **Vision Fallback**: `read_screen` and `find_and_tap` capture the display via `AccessibilityService.takeScreenshot` (API 30+) and send the base64 PNG to either the configured `MoondreamClient` endpoint or the active provider's vision model.

### Key Files

| Path | Responsibility |
| :--- | :--- |
| [`MainActivity.kt`](app/src/main/kotlin/com/harvest/groqbot/MainActivity.kt) | Chat UI, 12-round tool-calling loop, quick-record & macro dialogs |
| [`GroqAccessibilityService.kt`](app/src/main/kotlin/com/harvest/groqbot/GroqAccessibilityService.kt) | Event recording, gesture/text replay, global actions, screenshots |
| [`FloatingButtonService.kt`](app/src/main/kotlin/com/harvest/groqbot/FloatingButtonService.kt) | Foreground `👁` overlay bubble, screen-read panel, live `▭ Track` loop |
| [`BoxOverlayView.kt`](app/src/main/kotlin/com/harvest/groqbot/BoxOverlayView.kt) | Touch-transparent canvas rendering tracked bounding boxes |
| [`LlmClient.kt`](app/src/main/kotlin/com/harvest/groqbot/network/LlmClient.kt) | OpenAI-compatible chat + tool-calling client (Groq & MiniMax) |
| [`MoondreamClient.kt`](app/src/main/kotlin/com/harvest/groqbot/network/MoondreamClient.kt) | `/point`, `/caption`, `/query`, and `/detect` HTTP client |
| [`MacroStore.kt`](app/src/main/kotlin/com/harvest/groqbot/macro/MacroStore.kt) | JSON macro persistence (`macros.json`) and built-in seed macros |
| [`AppPrefs.kt`](app/src/main/kotlin/com/harvest/groqbot/settings/AppPrefs.kt) | Provider enum (`GROQ`, `MINIMAX`), models, keys, Moondream endpoint |
| [`moondream-server/serve.py`](moondream-server/serve.py) | Local ONNX Moondream 0.5B HTTP server with `/point` emulation |

---

## Tools & Configuration

### LLM Tools Exposed to the Agent

| Tool | Parameters | Description |
| :--- | :--- | :--- |
| `list_macros` | — | Lists all saved macro names in `macros.json` |
| `start_recording` | `name` | Starts capturing clicks, long-presses, text, and scrolls |
| `stop_recording` | — | Stops recording and saves captured steps under `name` |
| `run_macro` | `name` | Backgrounds GroqBot and replays the named macro |
| `delete_macro` | `name` | Deletes a saved macro from `macros.json` |
| `open_app` | `name` | Fuzzy-matches installed launcher labels/packages and opens the app |
| `read_screen` | `question` *(optional)* | Screenshots the screen (API 30+) and describes or answers a question |
| `find_and_tap` | `description` | Calls Moondream `/point` (API 30+) and taps the estimated center |
| `global_action` | `action` | Executes `home`, `back`, `recents`, `notifications`, or `quick_settings` |
| `swipe_screen` | `direction` | Full-screen swipe: `left`, `right`, `up`, or `down` |

### Providers & Endpoints (`AppPrefs.kt`)

| Setting / Provider | Default Value | Purpose |
| :--- | :--- | :--- |
| **Groq** (`GROQ`) | `https://api.groq.com/openai/v1/chat/completions` | Chat model: `llama-3.3-70b-versatile`; Vision: `qwen/qwen3.6-27b` |
| **MiniMax** (`MINIMAX`) | `https://api.minimax.io/v1/text/chatcompletion_v2` | Chat & Vision model: `MiniMax-M3` |
| **Moondream Endpoint** | `https://api.moondream.ai/v1` | Cloud vision pointing/detection; set `http://127.0.0.1:3475` for local |
| **Android SDK Targets** | `minSdk 26` / `targetSdk 34` | `minSdk 26` base; API 28+ for scroll recording; API 30+ for screenshots |

---

## Offline Vision (`moondream-server/`)

Run Moondream 0.5B (`int8` ONNX) directly on your Android device in Termux so `find_and_tap`, `read_screen`, and live bounding-box tracking work with zero cloud calls:

```bash
# 1. Install native Termux ONNX dependencies & moondream
pkg install -y python-onnxruntime python-tokenizers
pip install "moondream==0.0.6" --no-deps

# 2. Download int8 weights (593 MiB)
mkdir -p ~/models
curl -L "https://huggingface.co/vikhyatk/moondream2/resolve/9dddae84d54db4ac56fe37817aeaeb502ed083e2/moondream-0_5b-int8.mf.gz?download=true" \
  | gunzip > ~/models/moondream-0_5b-int8.mf

# 3. Start local server on http://127.0.0.1:3475
./moondream-server/run.sh
```

Set **Moondream endpoint** in GroqBot to `http://127.0.0.1:3475` and leave the Moondream API key blank. Because the 0.5B model ships `caption`, `query`, and `detect` templates without `point`, `serve.py` emulates `/point` by taking the center of the first bounding box returned by `detect()`. See [`moondream-server/README.md`](moondream-server/README.md) for details.

---

## Notes & Limitations

- **Coordinate-based replay**: Taps and swipes replay at recorded pixel coordinates, so macros are tied to the recording device's screen size/orientation.
- **OS API requirements**: `read_screen`, `find_and_tap`, and the floating overlay require **Android 11+ (API 30+)** for `takeScreenshot`; scroll event recording (`TYPE_VIEW_SCROLLED` deltas) requires **Android 9+ (API 28+)**.
- **No background wake-word**: Chat commands run when interacting with GroqBot in-app; system-wide `home`/`back` steps are added via `global` macros rather than recorded as gestures.

---

If GroqBot saved you time or gave you ideas for on-device Android agents, consider starring the repository so others can find it.
