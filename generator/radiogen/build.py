"""Daily build: playlists -> host scripts (Claude via OpenRouter) -> voice clips (TTS) -> dist/manifest.json.

What gets written when (to keep text-to-speech costs down):
  - per-song intros/outros: once per song, cached
  - station IDs + time-of-day greetings ("evergreen"): once per host persona, cached
  - news, portfolio and ads: every day
The whole playlist plays; big playlists get song-specific lines for a fixed subset (see song_lines).
Changing a host's persona invalidates that station's cached lines.

Voices (config `tts`): lines voiced once (songs, IDs, greetings) use ElevenLabs; the daily segments use
`daily_engine` (default: local Kokoro on the Pi, free). ElevenLabs only voices what the remaining monthly
credits cover; lines left unvoiced are dropped from the manifest and picked up by a later build.
Audio files are named by a hash of (engine, voice, text), so a line is never voiced twice.

Usage:
  uv run radiogen                   # full build -> dist/ (what the phones download)
  uv run radiogen --dry-run         # scripts only, no voicing -> cache/preview.json (dist/ untouched)
  uv run radiogen --mock            # no network at all; fake data, to test the pipeline
  uv run radiogen --station capital # one station only
  uv run radiogen --skip-elevenlabs # voice only what the free local engine handles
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
DAILY = ["news", "portfolio", "ads", "weather"]
LOGOS_SRC = Path(__file__).resolve().parent.parent / "logos"
BADGE_COLORS = ["#E8B44A", "#C0563B", "#8E7CF0", "#F08A3C", "#4FB3A6", "#5B9BE6", "#E06C9F", "#9CC85B"]


def clip(text: str, voice: tuple) -> dict:
    h = hashlib.sha1(f"{'|'.join(voice)}|{text}".encode()).hexdigest()[:16]
    return {"file": f"audio/{h}.mp3", "text": text}


def voices_for(station: dict, tts_cfg: dict) -> dict[str, tuple]:
    """Voice per kind of line; each voice is (engine, voice, model).

    - host.voice_engine: "elevenlabs" (default) or "local" for the host's songs, IDs and greetings
    - news/portfolio: the newsreader's local voice if the station has one, else the daily engine
    - ads: station.ads_voice (local), else like news
    """
    host = station["host"]
    default_speed = tts_cfg.get("local_speed", 1.0)

    def local(v: str, speed: float | None = None, fx: str | None = None) -> tuple:
        sp = float(speed or default_speed)
        model = "kokoro" if sp == 1.0 else f"kokoro@{sp:g}"
        return ("local", v, model + (f"+{fx}" if fx else ""))

    if host.get("voice_engine", "elevenlabs") == "local":
        main = local(host.get("local_voice", "bm_fable"), host.get("local_speed"), host.get("local_fx"))
    else:
        main = ("elevenlabs", host["voice_id"], tts_cfg.get("elevenlabs_model", "eleven_v4_turbo"))
    if tts_cfg.get("daily_engine", "local") == "local":
        desk = station.get("newsreader") or host
        daily = local(desk.get("local_voice") or host.get("local_voice", "bm_fable"), desk.get("local_speed"), desk.get("local_fx"))
    else:
        daily = main
    ads = local(station["ads_voice"], station.get("ads_speed")) if station.get("ads_voice") else daily
    return {"main": main, "news": daily, "portfolio": daily, "ads": ads, "weather": daily}


def station_logo(station: dict) -> str | None:
    """Render logos/<id>.svg (or an automatic initials badge) to dist/logos/<id>-<hash>.png.
    Returns the manifest path, or None if no SVG renderer is installed (the app then draws initials)."""
    src = LOGOS_SRC / f"{station['id']}.svg"
    if src.exists():
        svg = src.read_text()
    else:
        words = [w for w in station["name"].replace(":", " ").split() if w[:1].isalpha()]
        initials = "".join(w[0].upper() for w in words[:2]) or "FM"
        color = station.get("color") or BADGE_COLORS[int(hashlib.sha1(station["id"].encode()).hexdigest(), 16) % len(BADGE_COLORS)]
        svg = (f'<svg xmlns="http://www.w3.org/2000/svg" width="512" height="512" viewBox="0 0 120 120">'
               f'<circle cx="60" cy="60" r="58" fill="{color}"/>'
               f'<text x="60" y="73" text-anchor="middle" font-family="DejaVu Sans, sans-serif" font-weight="bold" '
               f'font-size="36" fill="#15141B">{initials}</text></svg>')
    name = f"logos/{station['id']}-{hashlib.sha1(svg.encode()).hexdigest()[:10]}.png"
    out = DIST / name
    if not out.exists():
        try:
            import cairosvg
        except Exception:
            print("  ! cairosvg not installed: no station logo (uv sync --extra local-tts)")
            return None
        out.parent.mkdir(parents=True, exist_ok=True)
        cairosvg.svg2png(bytestring=svg.encode(), write_to=str(out), output_width=256, output_height=256)
    return name


def persona_key(station: dict, language: str) -> str:
    host = station["host"]
    raw = json.dumps([station["name"], host["name"], host["persona"], language])
    return hashlib.sha1(raw.encode()).hexdigest()[:12]


def lined_tracks(tracks: list, station: dict, scripted: dict, rule: dict) -> list:
    """Songs that get their own intros/outros. Small playlists: all of them. Big ones (over
    rule.threshold): a fixed set of rule.max, keeping songs already scripted so nothing is rewritten."""
    if len(tracks) <= rule.get("threshold", 60):
        return tracks
    limit = rule.get("max", 50)
    keep = [t for t in tracks if t.id in scripted][:limit]
    rest = [t for t in tracks if t.id not in scripted]
    rng = random.Random(f"{station['id']}-lines")
    return keep + rng.sample(rest, min(len(rest), limit - len(keep)))


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--mock", action="store_true")
    ap.add_argument("--station")
    ap.add_argument("--skip-elevenlabs", action="store_true", help="voice only with the local engine")
    ap.add_argument("--reuse-daily", action="store_true",
                    help="keep each station's current news/portfolio/ads (e.g. when adding a station mid-day)")
    args = ap.parse_args()
    load_dotenv(ROOT / ".env")

    cfg = yaml.safe_load((ROOT / "config" / "stations.yaml").read_text())
    language = cfg.get("language", "en")
    counts = cfg["daily_counts"]
    tts_cfg = cfg.get("tts", {})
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
        writer.configure(cfg.get("writer", {}))
        news = sources.headlines(cfg["news"]["feeds"], cfg["news"]["max_headlines"])
        portfolio = sources.portfolio_snapshot()
    cities = (cfg.get("weather") or {}).get("cities") or []
    forecast = ([{"city": c, "sky": "sunny", "high_c": 20, "low_c": 10} for c in cities] if args.mock
                else sources.weather(cities, CACHE_DIR) if cities else [])

    stations = [
        s for s in cfg["stations"]
        if s.get("enabled", True) and (not args.station or s["id"] == args.station)
    ]
    stations_out, needed = [], {}
    for station in stations:
        sid = station["id"]
        voices = voices_for(station, tts_cfg)
        voice = voices["main"]
        print(f"== {station['name']}")
        key = persona_key(station, language)
        st_cache = cache.get(sid)
        if not st_cache or st_cache.get("persona") != key:
            if st_cache:
                print("  host persona changed: rewriting all of this station's lines")
            st_cache = cache[sid] = {"persona": key, "tracks": {}, "evergreen": None, "quips": None}

        all_tracks = backend.playlist_tracks(station) if args.mock else spotify.playlist_tracks(station["playlist_id"])
        rule = cfg.get("song_lines", {})
        lined = lined_tracks(all_tracks, station, st_cache["tracks"], rule)
        big = len(lined) < len(all_tracks)
        print(f"  {len(all_tracks)} tracks in playlist, {len(lined)} with their own intros/outros")

        new = [t for t in lined if t.id not in st_cache["tracks"]]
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

        want_quips = big or bool(station.get("quips"))
        if want_quips and not st_cache.get("quips"):
            print("  writing general quips (once)")
            artists = list(dict.fromkeys(a.strip() for t in all_tracks for a in t.artists.split(",")))
            q = (backend.quip_lines(station) if args.mock
                 else writer.quip_lines(station, language, counts.get("quips", 20), artists))
            if q:
                st_cache["quips"] = q.quips
                save_cache()

        if args.reuse_daily and st_cache.get("daily"):
            from .writer import DailyLines
            print("  keeping the current news / portfolio / ads")
            daily = DailyLines(**{"weather": [], **st_cache["daily"]})
        else:
            print("  writing today's news / portfolio / ads")
            daily = (
                backend.daily_lines(station) if args.mock
                else writer.daily_lines(station, language, counts, today.isoformat(), news, portfolio, forecast)
            )
        if daily:
            st_cache["daily"] = daily.model_dump()
            save_cache()
        elif st_cache.get("daily"):
            print("  ! couldn't write today's segments: replaying the last ones")
            from .writer import DailyLines
            daily = DailyLines(**{"weather": [], **st_cache["daily"]})

        out_tracks = []
        lined_ids = {t.id for t in lined}
        for t in all_tracks:  # the whole playlist plays; only "lined" songs have their own intros/outros
            c = st_cache["tracks"].get(t.id) if t.id in lined_ids else None
            c = c or {"intros": [], "outros": []}
            out_tracks.append({
                "uri": t.uri, "name": t.name, "artists": t.artists, "duration_ms": t.duration_ms,
                "intros": [clip(x, voice) for x in c["intros"]],
                "outros": [clip(x, voice) for x in c["outros"]],
            })
        ev = st_cache["evergreen"] or {}
        pools = {p: [clip(x, voice) for x in ev.get(p, [])] for p in EVERGREEN}
        if want_quips:
            pools["quips"] = [clip(x, voice) for x in st_cache.get("quips") or []]
        pools |= {p: [clip(x, voices[p]) for x in (getattr(daily, p) if daily else [])] for p in DAILY}
        stations_out.append(
            {"id": sid, "name": station["name"], "host": station["host"]["name"], "logo": station_logo(station),
             "tracks": out_tracks, "pools": pools}
        )
        # priority decides what ElevenLabs voices first when credits are short: IDs/greetings, then songs
        for pool, clips in pools.items():
            for c in clips:
                needed[c["file"]] = (c["text"], voices[pool] if pool in DAILY else voice, 0 if pool in EVERGREEN + ["quips"] else 2)
        for t in out_tracks:
            for c in t["intros"] + t["outros"]:
                needed[c["file"]] = (c["text"], voice, 1)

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

    missing = sorted((f for f in needed if not (DIST / f).exists()), key=lambda f: needed[f][2])
    print(f"== {len(needed)} clips referenced, {len(missing)} need voicing")
    if args.mock:
        for f in missing:
            (DIST / f).parent.mkdir(parents=True, exist_ok=True)
            (DIST / f).write_bytes(b"x")  # placeholder
    else:
        from . import tts

        local_todo = [f for f in missing if needed[f][1][0] == "local"]
        eleven_todo = [f for f in missing if needed[f][1][0] == "elevenlabs"]
        for n, f in enumerate(local_todo, 1):
            text, (_, v, model), _ = needed[f]
            print(f"  [local {n}/{len(local_todo)}] {text[:60]}…")
            model, _, fx = model.partition("+")
            speed = float(model.split("@", 1)[1]) if "@" in model else 1.0
            tts.local(text, v, DIST / f, speed=speed, fx=fx or None)

        if eleven_todo and args.skip_elevenlabs:
            print(f"  skipping {len(eleven_todo)} ElevenLabs lines (--skip-elevenlabs)")
        elif eleven_todo:
            credits = tts.eleven_credits_left()
            print(f"  ElevenLabs credits left this month: {credits if credits is not None else 'unknown'}")
            spent = 0.0
            for n, f in enumerate(eleven_todo, 1):
                text, (_, v, model), _ = needed[f]
                cost = len(text) * tts.eleven_cost_multiplier(model)
                if credits is not None and spent + cost > credits:
                    left = len(eleven_todo) - n + 1
                    print(f"  ! out of ElevenLabs credits: {left} lines stay unvoiced until the next build after the reset")
                    break
                print(f"  [elevenlabs {n}/{len(eleven_todo)}] {text[:60]}…")
                tts.elevenlabs(text, v, model, DIST / f)
                spent += cost
            print(f"  ElevenLabs credits used: ~{int(spent)}")

    # Only ship clips that actually exist, so phones never try to download a missing file.
    def voiced(clips: list) -> list:
        return [c for c in clips if (DIST / c["file"]).exists() and (DIST / c["file"]).stat().st_size > 0]

    for st in stations_out:
        for t in st["tracks"]:
            t["intros"], t["outros"] = voiced(t["intros"]), voiced(t["outros"])
        st["pools"] = {p: voiced(c) for p, c in st["pools"].items()}

    # Drop audio no longer referenced (full builds only, so a one-station build doesn't wipe the others).
    if not args.station and AUDIO.exists():
        for p in AUDIO.glob("*.mp3"):
            if f"audio/{p.name}" not in needed:
                p.unlink()
        logos = {st["logo"] for st in stations_out if st.get("logo")}
        for p in (DIST / "logos").glob("*.png"):
            if f"logos/{p.name}" not in logos:
                p.unlink()

    DIST.mkdir(exist_ok=True)
    (DIST / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=1))
    print(f"== wrote {DIST / 'manifest.json'}")


if __name__ == "__main__":
    main()
