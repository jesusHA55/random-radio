"""Writes host lines with Claude, in each host's persona."""
from __future__ import annotations

import json

import anthropic
from pydantic import BaseModel

from .spotify import Track

MODEL = "claude-opus-5-5"

_client: anthropic.Anthropic | None = None


def _get_client() -> anthropic.Anthropic:
    global _client
    if _client is None:
        _client = anthropic.Anthropic()
    return _client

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
    track_id: str
    intros: list[str]   # said right before the song starts (can hype title/artist)
    outros: list[str]   # said right after it ends ("That was …")


class TrackBatch(BaseModel):
    tracks: list[TrackLines]


class DailyLines(BaseModel):
    idents: list[str]
    news: list[str]
    portfolio: list[str]
    ads: list[str]
    morning: list[str]
    afternoon: list[str]
    evening: list[str]
    night: list[str]


def _system(station: dict, language: str) -> str:
    host = station["host"]
    return (
        STYLE_RULES.format(language=language)
        + f"\nStation: {station['name']}\nHost: {host['name']}\nPersona: {host['persona'].strip()}\n"
    )


def _call(system: str, prompt: str, schema: type[BaseModel]) -> BaseModel | None:
    resp = _get_client().beta.messages.parse(
        model=MODEL,
        max_tokens=16000,
        betas=["server-side-fallback-2026-07-01"],
        fallbacks="default",
        output_config={"effort": "medium"},
        system=system,
        messages=[{"role": "user", "content": prompt}],
        output_format=schema,
    )
    if resp.stop_reason == "refusal":
        print(f"  ! Claude declined this batch ({getattr(resp.stop_details, 'category', None)}); skipping")
        return None
    return resp.parsed_output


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


def daily_lines(
    station: dict, language: str, counts: dict, today: str, news: list[str], portfolio: dict | None
) -> DailyLines | None:
    segs = set(station.get("segments", []))
    parts = [
        f"Today is {today}. Write today's material for the station.",
        f"- idents: {counts['idents']} station-ID lines (name the station).",
        f"- ads: {counts['ads'] if 'ads' in segs else 0} fake ads for invented products, read the way this host would.",
        f"- morning/afternoon/evening/night: {counts['time_of_day']} each, greeting listeners at that time of day.",
    ]
    if "news" in segs and news:
        parts.append(f"- news: {counts['news']} short comedic takes on these headlines:\n" + "\n".join(f"  * {h}" for h in news))
    else:
        parts.append("- news: return an empty list.")
    if "portfolio" in segs and portfolio:
        parts.append(
            f"- portfolio: {counts['portfolio']} bits reacting to today's Mosa Capital portfolio moves. "
            "Each bit focuses on one or two books or markets with the most dramatic story (a big day, "
            "beating or trailing its benchmark, the market rundown headline). Round numbers the way a person "
            "would say them aloud; never read out a list of figures:\n"
            + json.dumps(portfolio, ensure_ascii=False)
        )
    else:
        parts.append("- portfolio: return an empty list.")
    return _call(_system(station, language), "\n".join(parts), DailyLines)
