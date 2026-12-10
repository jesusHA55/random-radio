"""Daily build: playlists -> host scripts (Claude via OpenRouter) -> voice clips (TTS) -> dist/manifest.json.

What gets written when (to keep text-to-speech costs down):
  - per-song intros/outros: once per song, cached
  - station IDs + time-of-day greetings ("evergreen"): once per host persona, cached
  - news, portfolio and ads: every day
Each station plays at most `max_tracks` songs, a random sample that rotates every `rotate_days` days.
Changing a host's persona or voice invalidates that station's cached lines.
Audio files are named by a hash of (voice, text), so a line is never voiced twice.

Usage:
  uv run radiogen                   # full build -> dist/ (what the phones download)
  uv run radiogen --dry-run         # scripts only, no voicing -> cache/preview.json (dist/ untouched)
  uv run radiogen --mock            # no network at all; fake data, to test the pipeline
  uv run radiogen --station capital # one station only
"""
from __future__ import annotations

import argparse
import datetime as dt
import hashlib
import json
import random
from pathlib import Path

import yaml
from dotenv import load_dotenv

ROOT = Path(__file__).resolve().parent.parent
DIST = ROOT / "dist"
AUDIO = DIST / "audio"
CACHE_DIR = ROOT / "cache"
CACHE = CACHE_DIR / "lines.json"
PREVIEW = CACHE_DIR / "preview.json"
BATCH = 25
EVERGREEN = ["idents", "morning", "afternoon", "evening", "night"]
DAILY = ["news", "portfolio", "ads"]


def clip(text: str, voice_id: str) -> dict:
    h = hashlib.sha1(f"{voice_id}|{text}".encode()).hexdigest()[:16]
    return {"file": f"audio/{h}.mp3", "text": text}


def persona_key(station: dict, language: str) -> str:
    host = station["host"]
    raw = json.dumps([station["name"], host["name"], host["persona"], host["voice_id"], language])
    return hashlib.sha1(raw.encode()).hexdigest()[:12]


def pick_tracks(tracks: list, station: dict, today: dt.date) -> list:
    limit = station.get("max_tracks", 40)
    if len(tracks) <= limit:
        return tracks
    period = today.toordinal() // station.get("rotate_days", 7)
    return random.Random(f"{station['id']}-{period}").sample(tracks, limit)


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
    today = dt.date.today()
    cache: dict = json.loads(CACHE.read_text()) if CACHE.exists() else {}

    def save_cache() -> None:
        CACHE_DIR.mkdir(exist_ok=True)
        CACHE.write_text(json.dumps(cache, ensure_ascii=False, indent=1))

    if args.mock:
        from . import mock as backend
        news, portfolio = backend.headlines(), backend.portfolio_snapshot()
    else:
        from . import sources, spotify, writer
        news = sources.headlines(cfg["news"]["feeds"], cfg["news"]["max_headlines"])
        portfolio = sources.portfolio_snapshot()

    stations = [
        s for s in cfg["stations"]
        if s.get("enabled", True) and (not args.station or s["id"] == args.station)
    ]
    stations_out, needed = [], {}
    for station in stations:
        sid, voice = station["id"], station["host"]["voice_id"]
        print(f"== {station['name']}")
        key = persona_key(station, language)
        st_cache = cache.get(sid)
        if not st_cache or st_cache.get("persona") != key:
            if st_cache:
                print("  host persona/voice changed: rewriting all of this station's lines")
            st_cache = cache[sid] = {"persona": key, "tracks": {}, "evergreen": None}

        all_tracks = backend.playlist_tracks(station) if args.mock else spotify.playlist_tracks(station["playlist_id"])
        tracks = pick_tracks(all_tracks, station, today)
        print(f"  {len(all_tracks)} tracks in playlist, {len(tracks)} on air this rotation")

        new = [t for t in tracks if t.id not in st_cache["tracks"]]
        for i in range(0, len(new), BATCH):
            chunk = new[i : i + BATCH]
            print(f"  writing lines for new tracks {i + 1}-{i + len(chunk)} of {len(new)}")
            lines = backend.track_lines(chunk) if args.mock else writer.track_lines(station, language, chunk)
            for tl in lines:
                st_cache["tracks"][tl.track_id] = {"intros": tl.intros, "outros": tl.outros}
            save_cache()

        if not st_cache["evergreen"]:
            print("  writing station IDs and greetings (once)")
            ev = backend.evergreen_lines(station) if args.mock else writer.evergreen_lines(station, language, counts)
            if ev:
                st_cache["evergreen"] = ev.model_dump()
                save_cache()

        print("  writing today's news / portfolio / ads")
        daily = (
            backend.daily_lines(station) if args.mock
            else writer.daily_lines(station, language, counts, today.isoformat(), news, portfolio)
        )

        out_tracks = []
        for t in tracks:
            c = st_cache["tracks"].get(t.id, {"intros": [], "outros": []})
            out_tracks.append({
                "uri": t.uri, "name": t.name, "artists": t.artists, "duration_ms": t.duration_ms,
                "intros": [clip(x, voice) for x in c["intros"]],
                "outros": [clip(x, voice) for x in c["outros"]],
            })
        ev = st_cache["evergreen"] or {}
        pools = {p: [clip(x, voice) for x in ev.get(p, [])] for p in EVERGREEN}
        pools |= {p: [clip(x, voice) for x in (getattr(daily, p) if daily else [])] for p in DAILY}
        stations_out.append(
            {"id": sid, "name": station["name"], "host": station["host"]["name"], "tracks": out_tracks, "pools": pools}
        )
        for t in out_tracks:
            for c in t["intros"] + t["outros"]:
                needed[c["file"]] = (c["text"], voice)
        for clips in pools.values():
            for c in clips:
                needed[c["file"]] = (c["text"], voice)

    manifest = {
        "generated_at": dt.datetime.now(dt.timezone.utc).isoformat(),
        "date": today.isoformat(),
        "stations": stations_out,
    }

    if args.dry_run:
        CACHE_DIR.mkdir(exist_ok=True)
        PREVIEW.write_text(json.dumps(manifest, ensure_ascii=False, indent=1))
        chars = sum(len(t) for f, (t, _) in needed.items() if not (DIST / f).exists())
        print(f"== dry run: {len(needed)} clips, ~{chars} characters would be voiced. Scripts in {PREVIEW}")
        return

    missing = [f for f in needed if not (DIST / f).exists()]
    print(f"== {len(needed)} clips referenced, {len(missing)} need voicing "
          f"(~{sum(len(needed[f][0]) for f in missing)} characters)")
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

    # Drop audio no longer referenced (full builds only, so a one-station build doesn't wipe the others).
    if not args.station and AUDIO.exists():
        for p in AUDIO.glob("*.mp3"):
            if f"audio/{p.name}" not in needed:
                p.unlink()

    DIST.mkdir(exist_ok=True)
    (DIST / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=1))
    print(f"== wrote {DIST / 'manifest.json'}")


if __name__ == "__main__":
    main()
