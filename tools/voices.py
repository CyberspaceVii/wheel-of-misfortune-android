#!/usr/bin/env python3
"""Render Piper voice lines for slot labels, exactly as upstream's ops/worker.py does
(en_GB-cori-high, length_scale 1.12, ffmpeg adelay + loudnorm → mp3), named the way the game
looks them up: media/tts/sha256("en_GB-cori-high\\n" + label).mp3.

  voices.py OUT_DIR SOURCE...

SOURCE is a wheels JSON (a list of wheels like upstream/server/starter-wheels.json, or one wheel)
or a text file with one label per line (the phone's voice-queue.txt). Lines that already exist
in OUT_DIR are skipped, so OUT_DIR doubles as the cache.

Model: $WOM_VOICE_MODEL, default ~/.local/share/piper/voices/en_GB-cori-high.onnx (the .onnx.json
beside it). Voices: https://huggingface.co/rhasspy/piper-voices (en/en_GB/cori/high).
"""

import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
import wave
from pathlib import Path

VOICE = "en_GB-cori-high"
VOICE_AF = "adelay=60,loudnorm=I=-16:TP=-1.5:LRA=11"
MODEL = Path(os.environ.get("WOM_VOICE_MODEL",
                            Path.home() / ".local/share/piper/voices" / f"{VOICE}.onnx"))


def norm_label(s: str) -> str:
    """api.php text($label, 48): whitespace collapsed, control chars dropped, trimmed, 48 chars."""
    s = re.sub(r"\s+", " ", s)
    s = re.sub(r"[\x00-\x1f\x7f]", "", s)
    return s.strip()[:48]


def labels(src: Path):
    raw = src.read_text(encoding="utf-8")
    try:
        data = json.loads(raw)
    except json.JSONDecodeError:
        return [norm_label(l) for l in raw.splitlines()]
    wheels = data if isinstance(data, list) else [data]
    return [norm_label(str(it.get("label", ""))) for w in wheels for it in w.get("items", [])]


def main():
    if len(sys.argv) < 3:
        sys.exit(__doc__)
    out = Path(sys.argv[1])
    out.mkdir(parents=True, exist_ok=True)
    todo = {}
    for src in sys.argv[2:]:
        for label in labels(Path(src)):
            if not label:
                continue
            name = hashlib.sha256(f"{VOICE}\n{label}".encode()).hexdigest() + ".mp3"
            if not (out / name).exists():
                todo[name] = label
    if not todo:
        print("voices: nothing to render")
        return
    from piper import PiperVoice, SynthesisConfig  # only needed when there's work

    voice = PiperVoice.load(str(MODEL))
    cfg = SynthesisConfig(length_scale=1.12)
    with tempfile.TemporaryDirectory() as tmp:
        wav = Path(tmp) / "v.wav"
        for i, (name, label) in enumerate(sorted(todo.items(), key=lambda kv: kv[1]), 1):
            text = " ".join(label.split())[:200]  # worker.py's synthesis text
            with wave.open(str(wav), "wb") as w:
                voice.synthesize_wav(text, w, syn_config=cfg)
            part = out / f".{name}.part"
            subprocess.run(["ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "error", "-y", "-i", str(wav),
                            "-af", VOICE_AF, "-ar", "44100", "-ac", "1", "-c:a", "libmp3lame", "-q:a", "4",
                            "-f", "mp3", str(part)], check=True)
            os.replace(part, out / name)
            print(f"voices: [{i}/{len(todo)}] {label}")


if __name__ == "__main__":
    main()
