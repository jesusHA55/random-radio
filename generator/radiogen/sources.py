"""Topical inputs for the hosts: news headlines and portfolio moves."""
from __future__ import annotations

import json
import os
import subprocess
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


def _pct(x) -> float | None:
    return None if x is None else round(100 * x, 2)


def oploc_snapshot(oploc_dir: str, markets: tuple[str, ...] = ("us", "eu", "jp")) -> dict:
    """Mosa Capital figures from the opportunity-locator app on the Pi.

    Runs its own read-only summary (`OPLOC_MARKET=<m> python -m oploc.home`), which only reads files
    its daily jobs saved: no network, no IBKR connection. Returned in a compact, percent-based form.
    """
    root = Path(oploc_dir).expanduser()
    out: dict = {"name": "Mosa Capital", "note": "paper-trading books; 'simulated' ones are simulations", "markets": []}
    for m in markets:
        try:
            r = subprocess.run(
                [str(root / ".venv" / "bin" / "python"), "-m", "oploc.home"],
                cwd=root, env={**os.environ, "OPLOC_MARKET": m}, capture_output=True, text=True, timeout=180,
            )
            d = json.loads(r.stdout.strip().splitlines()[-1])
        except Exception as exc:  # one market failing shouldn't silence the others
            print(f"  ! oploc {m}: {exc}")
            continue
        market = {
            "market": m,
            "benchmark": d.get("benchmark"),
            "books": [
                {
                    "name": b["label"],
                    "simulated": b.get("simulated", False),
                    "today_pct": _pct(b.get("day")),
                    "since_start_pct": _pct(b.get("ret")),
                    "benchmark_since_start_pct": _pct(b.get("bench_ret")),
                    "since": b.get("start"),
                }
                for b in d.get("books", [])
            ],
        }
        if c := d.get("cycle"):
            market["cycle"] = {"score_0_100": c.get("score"), "zone": c.get("zone"), "change_3m": c.get("change_3m")}
        if rd := d.get("rundown"):
            market["market_rundown"] = {"headline": rd.get("headline"), "watch": rd.get("watch", [])}
        if ib := d.get("ibkr"):
            market["ibkr_paper_account"] = {"today_pct": _pct(ib.get("day")), "since_start_pct": _pct(ib.get("ret")),
                                            "spy_same_period_pct": _pct(ib.get("spy_ret"))}
        out["markets"].append(market)
    return out


def portfolio_snapshot() -> dict | None:
    """Reads PORTFOLIO_SOURCE:
      oploc:<dir>   the Mosa Capital opportunity-locator app (see oploc_snapshot)
      http(s)://…   a JSON endpoint
      <path>        a local JSON file (shape: data/portfolio.example.json)
    Returns None if not configured.
    """
    src = os.environ.get("PORTFOLIO_SOURCE", "").strip()
    if not src:
        return None
    if src.startswith("oploc:"):
        return oploc_snapshot(src.removeprefix("oploc:"))
    if src.startswith(("http://", "https://")):
        resp = requests.get(src, timeout=20)
        resp.raise_for_status()
        return resp.json()
    path = Path(src)
    if not path.exists():
        return None
    return json.loads(path.read_text())
