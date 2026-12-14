"""Writes host lines with Claude (via OpenRouter), in each host's persona."""
from __future__ import annotations

import json
import os

import requests
from pydantic import BaseModel, ConfigDict, ValidationError

from .spotify import Track

OPENROUTER_URL = "https://openrouter.ai/api/v1/chat/completions"
DEFAULT_MODEL = "anthropic/claude-opus-5.5"

# Set from stations.yaml `writer:` by configure(). OPENROUTER_MODEL in .env overrides `model`.
SETTINGS = {"model": DEFAULT_MODEL, "daily_model": None, "effort": "medium"}
OUT_OF_CREDITS = False  # set after an HTTP 402: skip further calls, the build carries on with cached lines


def configure(cfg: dict) -> None:
    SETTINGS.update({k: v for k, v in (cfg or {}).items() if v})
    if os.environ.get("OPENROUTER_MODEL"):
        SETTINGS["model"] = os.environ["OPENROUTER_MODEL"]

STYLE_RULES = """\
You write radio-host scripts for a private, satirical GTA-style car radio.
Rules:
- Stay fully in the host's character. Parody, absurd, punchy. Short sentences that sound natural spoken aloud.
- Each line is ONE spoken bit, 1–3 sentences, roughly 5–15 seconds read aloud. No stage directions, no emojis, no sound-effect notes.
- Fake ads advertise invented products and companies only. Never name real brands in ads.
- News bits riff on the real headline but are clearly comedic commentary, not reporting. Do not invent fake facts presented as real.
- Portfolio bits react to the given numbers with the host's attitude. Never give investment advice or tell anyone to buy or sell.
- Write in {language}.
"""


class TrackLines(BaseModel):
    model_config = ConfigDict(extra="forbid")
    track_id: str
    intros: list[str]   # said right before the song starts (can hype title/artist)
    outros: list[str]   # said right after it ends ("That was …")


class TrackBatch(BaseModel):
    model_config = ConfigDict(extra="forbid")
    tracks: list[TrackLines]


class EvergreenLines(BaseModel):
    """Written once per host persona and reused every day."""
    model_config = ConfigDict(extra="forbid")
    idents: list[str]
    morning: list[str]
    afternoon: list[str]
    evening: list[str]
    night: list[str]


class QuipLines(BaseModel):
    """General between-song banter for playlists too big to script song by song."""
    model_config = ConfigDict(extra="forbid")
    quips: list[str]


class DailyLines(BaseModel):
    """Rewritten every day: these react to what happened."""
    model_config = ConfigDict(extra="forbid")
    news: list[str]
    portfolio: list[str]
    ads: list[str]
    weather: list[str]


def _system(station: dict, language: str) -> str:
    host = station["host"]
    return (
        STYLE_RULES.format(language=language)
        + f"\nStation: {station['name']}\nHost: {host['name']}\nPersona: {host['persona'].strip()}\n"
    )


def _inline_refs(schema: dict) -> dict:
    """Strict JSON-schema mode is happiest without $ref, so inline pydantic's $defs."""
    defs = schema.pop("$defs", {})

    def walk(node):
        if isinstance(node, dict):
            if "$ref" in node:
                return walk(defs[node["$ref"].split("/")[-1]])
            return {k: walk(v) for k, v in node.items()}
        if isinstance(node, list):
            return [walk(v) for v in node]
        return node

    return walk(schema)


def _call(system: str, prompt: str, schema: type[BaseModel], model: str | None = None) -> BaseModel | None:
    global OUT_OF_CREDITS
    if OUT_OF_CREDITS:
        return None
    body = {
        "model": model or SETTINGS["model"],
        "max_tokens": 16000,
        "reasoning": {"effort": SETTINGS["effort"]},
        "messages": [{"role": "system", "content": system}, {"role": "user", "content": prompt}],
        "response_format": {
            "type": "json_schema",
            "json_schema": {"name": schema.__name__, "strict": True, "schema": _inline_refs(schema.model_json_schema())},
        },
    }
    headers = {"Authorization": f"Bearer {os.environ['OPENROUTER_API_KEY']}", "X-Title": "GTA Radio"}
    for attempt in (1, 2):
        try:
            resp = requests.post(OPENROUTER_URL, json=body, headers=headers, timeout=600)
        except requests.RequestException as exc:
            print(f"  ! OpenRouter unreachable (attempt {attempt}): {exc}")
            continue
        if resp.status_code == 402:
            OUT_OF_CREDITS = True
            print("  ! OpenRouter is out of credits: no more writing this run (using cached lines)")
            return None
        if resp.status_code >= 400:
            print(f"  ! OpenRouter HTTP {resp.status_code} (attempt {attempt}): {resp.text[:300]}")
            continue
        choice = resp.json()["choices"][0]
        content = (choice.get("message") or {}).get("content") or ""
        try:
            return schema.model_validate_json(content)
        except ValidationError as exc:
            reason = choice.get("finish_reason")
            print(f"  ! unusable reply (attempt {attempt}, finish_reason={reason}): {str(exc)[:200]}")
    return None


def track_lines(station: dict, language: str, tracks: list[Track]) -> list[TrackLines]:
    listing = json.dumps(
        [{"track_id": t.id, "title": t.name, "artists": t.artists, "album": t.album, "year": t.year} for t in tracks],
        ensure_ascii=False,
    )
    prompt = (
        "For each track below, write 2 intros and 2 outros in the host's voice. "
        "Mention the title and/or artist naturally; vary the jokes; reference the year or album when it's funny. "
        f"Return one entry per track_id.\n\nTracks:\n{listing}"
    )
    out = _call(_system(station, language), prompt, TrackBatch)
    return out.tracks if out else []


def evergreen_lines(station: dict, language: str, counts: dict) -> EvergreenLines | None:
    prompt = "\n".join([
        "Write this host's reusable material. It will be replayed for weeks, so avoid dates, weekdays or current events.",
        f"- idents: {counts['idents']} station-ID lines (name the station).",
        f"- morning/afternoon/evening/night: {counts['time_of_day']} each, greeting listeners at that time of day.",
    ])
    return _call(_system(station, language), prompt, EvergreenLines)


def quip_lines(station: dict, language: str, count: int, sample_artists: list[str]) -> QuipLines | None:
    prompt = "\n".join([
        f"Write {count} general quips this host says between songs. They play before ANY song in a big playlist, "
        "so never name a specific song or artist and never say what is coming next. Make them the heart of the "
        "show: opinions, running gags, rants, tiny stories, observations, callbacks to the host's world and life. "
        "Vary length and mood; reusable for weeks, so no dates or current events.",
        "For flavour only, the playlist includes artists like: " + ", ".join(sample_artists[:25]),
        *([f"What these quips should be about: {station['quips_brief'].strip()}"] if station.get("quips_brief") else []),
    ])
    return _call(_system(station, language), prompt, QuipLines)


def _daily_system(station: dict, language: str) -> str:
    desk = station.get("newsreader")
    if not desk:
        return _system(station, language)
    return (
        STYLE_RULES.format(language=language)
        + f"\nStation: {station['name']} (main host: {station['host']['name']}, {station['host']['persona'].strip()})\n"
        + f"News desk: {desk['name']}. Persona: {desk['persona'].strip()}\n"
        + "The news and portfolio items below are read by the news desk, in the news desk's own voice and "
        "attitude (not the main host's). Ads are standalone commercials voiced by an announcer.\n"
    )


def daily_lines(
    station: dict, language: str, counts: dict, today: str, news: list[str], portfolio: dict | None,
    weather: list[dict] | None = None,
) -> DailyLines | None:
    segs = set(station.get("segments", []))
    desk = station.get("newsreader")
    reader = f"{desk['name']} on the news desk" if desk else "the host"
    ads_line = (
        f"- ads: {counts['ads'] if 'ads' in segs else 0} short in-character monologues (this station has NO "
        f"commercials; these fill the ad breaks instead): {station['breaks_brief'].strip()}"
        if station.get("breaks_brief") else None
    )
    parts = [
        f"Today is {today}. Write today's material for the station.",
        ads_line or f"- ads: {counts['ads'] if 'ads' in segs else 0} fake commercials for invented products, "
        + ("as standalone ads read by a commercial announcer." if desk else "read the way this host would.")
        + (f" What this station advertises: {station['ads_brief'].strip()}" if station.get("ads_brief") else ""),
    ]
    if "news" in segs and news:
        parts.append(
            f"- news: {counts['news']} short comedic news items read by {reader}, each riffing on one of these headlines:\n"
            + "\n".join(f"  * {h}" for h in news)
        )
    else:
        parts.append("- news: return an empty list.")
    if "portfolio" in segs and portfolio:
        parts.append(
            f"- portfolio: {counts['portfolio']} market-report items on today's Mosa Capital portfolio moves, read by {reader}. "
            "Each focuses on one or two books or markets with the most dramatic story (a big day, "
            "beating or trailing its benchmark, the market rundown headline). Round numbers the way a person "
            "would say them aloud; never read out a list of figures:\n"
            + json.dumps(portfolio, ensure_ascii=False)
        )
    else:
        parts.append("- portfolio: return an empty list.")
    if "weather" in segs and weather:
        parts.append(
            f"- weather: {counts.get('weather', 2)} weather-and-traffic bits read by {reader}, for the cities "
            "where this station's listeners live. Each bit covers all of these cities. The weather must match "
            "this forecast (round numbers, said the way a person would). The traffic part is obviously absurd, "
            "invented comedy that comes from this host's own world and obsessions (never a real-sounding "
            "incident); every bit invents a different kind of traffic chaos:\n"
            + json.dumps(weather, ensure_ascii=False)
        )
    else:
        parts.append("- weather: return an empty list.")
    return _call(_daily_system(station, language), "\n".join(parts), DailyLines, model=SETTINGS["daily_model"])
