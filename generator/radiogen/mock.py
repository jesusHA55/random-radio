"""Offline stand-ins for every external call, used by `radiogen --mock`."""
from __future__ import annotations

from .spotify import Track
from .writer import DailyLines, TrackLines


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


def daily_lines(station: dict) -> DailyLines:
    s = station["name"]
    return DailyLines(
        idents=[f"You're listening to {s}."], news=["News bit."], portfolio=["Portfolio bit."], ads=["Buy Glorp."],
        morning=["Morning!"], afternoon=["Afternoon!"], evening=["Evening!"], night=["Night owls!"],
    )
