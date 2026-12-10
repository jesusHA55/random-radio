"""Text-to-speech engines.

- elevenlabs: expressive, paid per character (Turbo/Flash models cost half). Used for lines voiced once.
- local:      Kokoro, an open-source model running on the Pi's CPU. Free and unlimited, less expressive.
              Used for the daily segments. Needs the `local-tts` extra (uv sync --extra local-tts).
"""
from __future__ import annotations

import os
import subprocess
import tempfile
from pathlib import Path

import requests

ELEVEN = "https://api.elevenlabs.io/v1"
KOKORO_DIR = Path.home() / ".cache" / "radiogen-tts"
KOKORO_FILES = {
    "kokoro-v1.0.onnx": "https://github.com/thewh1teagle/kokoro-onnx/releases/download/model-files-v1.0/kokoro-v1.0.onnx",
    "voices-v1.0.bin": "https://github.com/thewh1teagle/kokoro-onnx/releases/download/model-files-v1.0/voices-v1.0.bin",
}


# ---- ElevenLabs ----

def eleven_cost_multiplier(model_id: str) -> float:
    return 0.5 if any(k in model_id for k in ("turbo", "flash", "conversational")) else 1.0


def eleven_credits_left() -> int | None:
    resp = requests.get(f"{ELEVEN}/user/subscription", headers={"xi-api-key": os.environ["ELEVENLABS_API_KEY"]}, timeout=20)
    if not resp.ok:
        return None
    d = resp.json()
    return int(d["character_limit"]) - int(d["character_count"])


def elevenlabs(text: str, voice_id: str, model_id: str, out_path: Path) -> None:
    resp = requests.post(
        f"{ELEVEN}/text-to-speech/{voice_id}",
        params={"output_format": "mp3_44100_128"},
        headers={"xi-api-key": os.environ["ELEVENLABS_API_KEY"]},
        json={
            "text": text,
            "model_id": model_id,
            "voice_settings": {"stability": 0.35, "similarity_boost": 0.8, "style": 0.6},
        },
        timeout=120,
    )
    resp.raise_for_status()
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_bytes(resp.content)


# ---- Kokoro (local) ----

_kokoro = None


def _load_kokoro():
    global _kokoro
    if _kokoro is None:
        from kokoro_onnx import Kokoro  # optional dependency

        KOKORO_DIR.mkdir(parents=True, exist_ok=True)
        for name, url in KOKORO_FILES.items():
            dest = KOKORO_DIR / name
            if not dest.exists() or dest.stat().st_size == 0:
                print(f"  downloading {name} (one time)…")
                with requests.get(url, stream=True, timeout=60) as r:
                    r.raise_for_status()
                    tmp = dest.with_suffix(".part")
                    with open(tmp, "wb") as f:
                        for chunk in r.iter_content(1 << 20):
                            f.write(chunk)
                    tmp.rename(dest)
        _kokoro = Kokoro(str(KOKORO_DIR / "kokoro-v1.0.onnx"), str(KOKORO_DIR / "voices-v1.0.bin"))
    return _kokoro


# Optional audio effects for local voices (ffmpeg -af filter chains).
FX = {
    # 1960s tube radio / PA speaker: narrow band, a bit of drive, faint room echo
    "vintage": "highpass=f=320,lowpass=f=3200,acompressor=threshold=-18dB:ratio=4,"
               "aecho=0.8:0.5:40:0.18,volume=1.6",
    # shortwave: even narrower, slightly harsher
    "shortwave": "highpass=f=500,lowpass=f=2600,acrusher=bits=10:mix=0.25,volume=1.8",
}


def local(text: str, voice: str, out_path: Path, speed: float = 1.0, fx: str | None = None) -> None:
    import soundfile as sf

    samples, rate = _load_kokoro().create(text, voice=voice, speed=speed, lang="en-gb" if voice[:1] == "b" else "en-us")
    out_path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(suffix=".wav") as wav:
        sf.write(wav.name, samples, rate)
        subprocess.run(
            ["ffmpeg", "-loglevel", "error", "-y", "-i", wav.name, *(["-af", FX[fx]] if fx else []),
             "-b:a", "96k", str(out_path)], check=True
        )
