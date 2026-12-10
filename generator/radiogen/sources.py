"""Topical inputs for the hosts: news headlines and portfolio moves."""
from __future__ import annotations

import json
import os
from pathlib import Path

import feedparser
import requests


def headlines(feeds: list[str], limit: int) -> list[str]:
    out: list[str] = []
    for url in feeds:
        parsed = feedparser.parse(url)
        for entry in parsed.entries[:limit]:
            title = entry.get("title", "").strip()
            summary = entry.get("summary", "").strip()
            if title:
                out.append(f"{title} — {summary[:200]}" if summary else title)
    return out[:limit]


def portfolio_snapshot() -> dict | None:
    """Reads PORTFOLIO_SOURCE: a local JSON path, or an http(s) URL (e.g. the Mosa Capital app on localhost).

    Expected shape: see data/portfolio.example.json. Returns None if not configured.
    """
    src = os.environ.get("PORTFOLIO_SOURCE", "").strip()
    if not src:
        return None
    if src.startswith(("http://", "https://")):
        resp = requests.get(src, timeout=20)
        resp.raise_for_status()
        return resp.json()
    path = Path(src)
    if not path.exists():
        return None
    return json.loads(path.read_text())
