"""Daily build: playlists -> host scripts (Claude) -> voice clips (TTS) -> dist/manifest.json.

Per-track intros/outros are written once per track and cached; only new tracks cost
anything. Idents, ads, time-of-day greetings, news and portfolio bits are rewritten daily.
Audio files are named by a hash of (voice, text), so unchanged lines are never re-voiced.

Usage:
  uv run radiogen                 # full build
  uv run radiogen --dry-run       # write scripts + manifest, skip text-to-speech
  uv run radiogen --mock          # no network at all; fake data, to test the pipeline
  uv run radiogen --station rebel # one station only
"""
from __future__ import annotations

import argparse
import datetime as dt
import hashlib
import json
from pathlib import Path

import yaml
from dotenv import load_dotenv

ROOT = Path(__file__).resolve().parent.parent
DIST = ROOT / "dist"
AUDIO = DIST / "audio"
CACHE = ROOT / "cache" / "track_lines.json"
BATCH = 25
POOLS = ["idents", "news", "portfolio", "ads", "morning", "afternoon", "evening", "night"]


def clip(text: str, voice_id: str) -> dict:
    h = hashlib.sha1(f"{voice_id}|{text}".encode()).hexdigest()[:16]
    return {"file": f"audio/{h}.mp3", "text": text}


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--mock", action="store_true")
    ap.add_argument("--station")
    args = ap.parse_args()
    load_dotenv(ROOT / ".env")

    cfg = yaml.safe_load((ROOT / "config" / "stations.yaml").read_text())
    language = cfg.get("language", "en")
    counts = cfg["daily_counts"]
    today = dt.date.today().isoformat()
    cache: dict = json.loads(CACHE.read_text()) if CACHE.exists() else {}

    if args.mock:
        from . import mock as backend
        news, portfolio = backend.headlines(), backend.portfolio_snapshot()
    else:
        from . import sources, spotify, writer  # noqa: F401
        backend = None
        news = sources.headlines(cfg["news"]["feeds"], cfg["news"]["max_headlines"])
        portfolio = sources.portfolio_snapshot()

    stations_out = []
    for station in cfg["stations"]:
        if args.station and station["id"] != args.station:
            continue
        sid, voice = station["id"], station["host"]["voice_id"]
        print(f"== {station['name']}")

        tracks = backend.playlist_tracks(station) if args.mock else spotify.playlist_tracks(station["playlist_id"])
        print(f"  {len(tracks)} tracks")
        st_cache = cache.setdefault(sid, {})
        new = [t for t in tracks if t.id not in st_cache]
        for i in range(0, len(new), BATCH):
            chunk = new[i : i + BATCH]
            print(f"  writing lines for tracks {i + 1}-{i + len(chunk)} of {len(new)} new")
            lines = backend.track_lines(chunk) if args.mock else writer.track_lines(station, language, chunk)
            for tl in lines:
                st_cache[tl.track_id] = {"intros": tl.intros, "outros": tl.outros}
            CACHE.parent.mkdir(exist_ok=True)
            CACHE.write_text(json.dumps(cache, ensure_ascii=False, indent=1))

        print("  writing today's segments")
        daily = (
            backend.daily_lines(station)
            if args.mock
            else writer.daily_lines(station, language, counts, today, news, portfolio)
        )

        out_tracks = []
        for t in tracks:
            c = st_cache.get(t.id, {"intros": [], "outros": []})
            out_tracks.append(
                {
                    "uri": t.uri,
                    "name": t.name,
                    "artists": t.artists,
                    "duration_ms": t.duration_ms,
                    "intros": [clip(x, voice) for x in c["intros"]],
                    "outros": [clip(x, voice) for x in c["outros"]],
                }
            )
        pools = {p: [clip(x, voice) for x in (getattr(daily, p) if daily else [])] for p in POOLS}
        stations_out.append(
            {"id": sid, "name": station["name"], "host": station["host"]["name"], "tracks": out_tracks, "pools": pools}
        )

    manifest = {"generated_at": dt.datetime.now(dt.timezone.utc).isoformat(), "date": today, "stations": stations_out}

    # Voice every clip that doesn't exist yet.
    needed: dict[str, tuple[str, str]] = {}
    for st, conf in zip(stations_out, [s for s in cfg["stations"] if not args.station or s["id"] == args.station]):
        voice = conf["host"]["voice_id"]
        for t in st["tracks"]:
            for c in t["intros"] + t["outros"]:
                needed[c["file"]] = (c["text"], voice)
        for clips in st["pools"].values():
            for c in clips:
                needed[c["file"]] = (c["text"], voice)

    missing = [f for f in needed if not (DIST / f).exists()]
    print(f"== {len(needed)} clips referenced, {len(missing)} need voicing")
    if not args.dry_run:
        if args.mock:
            for f in missing:
                (DIST / f).parent.mkdir(parents=True, exist_ok=True)
                (DIST / f).write_bytes(b"")  # placeholder
        else:
            from . import tts

            for n, f in enumerate(missing, 1):
                text, voice = needed[f]
                print(f"  [{n}/{len(missing)}] {text[:60]}…")
                tts.synthesize(text, voice, DIST / f)

        # Drop audio no longer referenced (only on full builds, so a one-station build doesn't wipe the others).
        if not args.station and AUDIO.exists():
            keep = set(needed)
            for p in AUDIO.glob("*.mp3"):
                if f"audio/{p.name}" not in keep:
                    p.unlink()

    DIST.mkdir(exist_ok=True)
    (DIST / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=1))
    print(f"== wrote {DIST / 'manifest.json'}")


if __name__ == "__main__":
    main()
