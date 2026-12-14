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
    import datetime as dt
    today = dt.date.today()
    out: dict = {
        "name": "Mosa Capital",
        "note": "paper-trading books; 'simulated' ones are simulations. 'today_pct' is the move on the "
                "market's 'as_of' trading day: name that day, don't call it today unless it is.",
        "today": today.isoformat(),
        "markets": [],
    }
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
        lasts = sorted(b["last"] for b in d.get("books", []) if b.get("last"))
        market = {
            "market": m,
            "as_of": lasts[-1] if lasts else (d.get("rundown") or {}).get("session"),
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
        ib = d.get("ibkr")
        stale = ib and ib.get("last") and (today - dt.date.fromisoformat(ib["last"][:10])).days > 4
        if stale:
            print(f"  ! oploc {m}: IBKR paper account last updated {ib['last']}: left out as stale")
        if ib and not stale:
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


# ---- Weather (Open-Meteo: free, no API key) ----

WMO = {
    0: "clear sky", 1: "mainly clear", 2: "partly cloudy", 3: "overcast", 45: "fog", 48: "freezing fog",
    51: "light drizzle", 53: "drizzle", 55: "heavy drizzle", 56: "freezing drizzle", 57: "freezing drizzle",
    61: "light rain", 63: "rain", 65: "heavy rain", 66: "freezing rain", 67: "freezing rain",
    71: "light snow", 73: "snow", 75: "heavy snow", 77: "snow grains", 80: "rain showers", 81: "rain showers",
    82: "violent rain showers", 85: "snow showers", 86: "heavy snow showers", 95: "thunderstorm",
    96: "thunderstorm with hail", 99: "thunderstorm with heavy hail",
}


def weather(cities: list[str], cache_dir: Path) -> list[dict]:
    """Today's forecast per city. City coordinates are looked up once and cached."""
    geo_file = cache_dir / "geo.json"
    geo = json.loads(geo_file.read_text()) if geo_file.exists() else {}
    out = []
    for city in cities:
        try:
            if city not in geo:
                r = requests.get("https://geocoding-api.open-meteo.com/v1/search",
                                 params={"name": city, "count": 1}, timeout=20)
                r.raise_for_status()
                hit = (r.json().get("results") or [None])[0]
                if not hit:
                    print(f"  ! weather: couldn't find {city}")
                    continue
                geo[city] = {"lat": hit["latitude"], "lon": hit["longitude"], "country": hit.get("country", "")}
                cache_dir.mkdir(exist_ok=True)
                geo_file.write_text(json.dumps(geo, ensure_ascii=False, indent=1))
            g = geo[city]
            r = requests.get("https://api.open-meteo.com/v1/forecast", params={
                "latitude": g["lat"], "longitude": g["lon"], "timezone": "auto", "forecast_days": 1,
                "daily": "weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max,wind_speed_10m_max",
            }, timeout=20)
            r.raise_for_status()
            d = r.json()["daily"]
            out.append({
                "city": city, "country": g["country"],
                "sky": WMO.get(d["weather_code"][0], "mixed"),
                "high_c": round(d["temperature_2m_max"][0]), "low_c": round(d["temperature_2m_min"][0]),
                "rain_chance_pct": d["precipitation_probability_max"][0],
                "max_wind_kmh": round(d["wind_speed_10m_max"][0]),
            })
        except Exception as exc:  # weather is a nice-to-have: never fail the build over it
            print(f"  ! weather for {city} failed: {exc}")
    return out
