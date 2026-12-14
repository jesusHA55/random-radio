"""Offline stand-ins for every external call, used by `radiogen --mock`."""
from __future__ import annotations

from .spotify import Track
from .writer import DailyLines, EvergreenLines, TrackLines


def headlines() -> list[str]:
    return ["Local man discovers his car has a radio"]


def portfolio_snapshot() -> dict:
    return {"portfolios": [{"name": "Mosa Growth", "total_change_pct": 1.8}]}


def playlist_tracks(station: dict) -> list[Track]:
    return [
        Track(f"spotify:track:{station['id']}{i}", f"{station['id']}{i}", f"Song {i}", "Some Band", "Album", "1984", 200_000)
        for i in range(3)
    ]


def track_lines(tracks: list[Track]) -> list[TrackLines]:
    return [TrackLines(track_id=t.id, intros=[f"Here's {t.name}!"], outros=[f"That was {t.name}."]) for t in tracks]


def evergreen_lines(station: dict) -> EvergreenLines:
    s = station["name"]
    return EvergreenLines(
        idents=[f"You're listening to {s}."], morning=["Morning!"], afternoon=["Afternoon!"],
        evening=["Evening!"], night=["Night owls!"],
    )


def daily_lines(station: dict) -> DailyLines:
    return DailyLines(news=["News bit."], portfolio=["Portfolio bit."], ads=["Buy Glorp."], weather=["Sunny-ish."])


def quip_lines(station: dict) -> "QuipLines":
    from .writer import QuipLines
    return QuipLines(quips=["Quip one.", "Quip two."])
