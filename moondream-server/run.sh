#!/data/data/com.termux/files/usr/bin/bash
# Starts the local Moondream server GroqBot's Android app talks to over
# http://127.0.0.1:3475. Keep this running in a Termux session (or a
# termux-services/tmux session) while using find_and_tap / local read_screen.
set -e
DIR="$(cd "$(dirname "$0")" && pwd)"
MODEL="${MOONDREAM_MODEL:-$HOME/models/moondream-0_5b-int8.mf}"
exec /data/data/com.termux/files/usr/bin/python3.14 "$DIR/serve.py" --model "$MODEL" --host 127.0.0.1 --port 3475
