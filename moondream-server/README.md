# Local Moondream server

Runs Moondream 0.5B (ONNX, int8) on-device in Termux so GroqBot's `find_and_tap` and
`read_screen` tools work fully offline — no Moondream cloud API key, no network round-trip.
Speaks the same HTTP contract as Moondream's cloud API (`POST /caption`, `/query`, `/detect`,
`/point`, all taking a base64 `image_url`), so `MoondreamClient.kt` works against either one by
just changing the endpoint.

## Setup (Termux, once)

```bash
pkg install -y python-onnxruntime python-tokenizers
pip install "moondream==0.0.6" --no-deps   # newer pypi releases dropped the local ONNX path
```

`onnxruntime`/`tokenizers` only have native Termux packages, not pip wheels, on Android — and
they install for `python3.14`, not whatever `python3` points at (check with `python3 --version`;
if it's not 3.14, run the server with `/data/data/com.termux/files/usr/bin/python3.14` explicitly,
same as `run.sh` already does).

Download the weights (593 MiB, int8) from the same commit the pip package's own README pins:

```bash
mkdir -p ~/models
curl -L -o ~/models/moondream-0_5b-int8.mf \
  "https://huggingface.co/vikhyatk/moondream2/resolve/9dddae84d54db4ac56fe37817aeaeb502ed083e2/moondream-0_5b-int8.mf.gz?download=true" \
  | gunzip > ~/models/moondream-0_5b-int8.mf
```

(`.mf` is Moondream's own packed weights+tokenizer format, unrelated to `.gguf`/ONNX files
elsewhere on this machine.)

## Run

```bash
./run.sh
```

Starts on `http://127.0.0.1:3475`. Leave it running in a Termux session while using the app —
GroqBot (a separate Android app) reaches it over loopback, same device.

Model load ~5s, image encode ~15-20s (CPU-bound, this is a phone), caption/query a further
~6-9s, detect/point (emulated from detect, see below) <1s once encoded.

## Point the app at it

In GroqBot: **Moondream endpoint** field → `http://127.0.0.1:3475` → Save. Leave the Moondream
API key field blank (unused for local). Flip it back to `https://api.moondream.ai/v1` (with a
key) to go back to cloud.

## Why /point is emulated

The 0.5B weights only ship `caption`/`query`/`detect` templates — no `point` template (that's a
2B/3.1 feature). `serve.py` detects this (`"point" not in model.templates`) and emulates it: runs
`detect()` for the described object and returns the center of the first bounding box, in the same
`{"points": [{"x":.., "y":..}]}` shape the cloud API returns — so `MoondreamClient.point()` needs
no special-casing on the Kotlin side.
