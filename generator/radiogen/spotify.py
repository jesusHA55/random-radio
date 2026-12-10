"""Spotify Web API access: one-time login (Authorization Code + PKCE) and playlist reads.

User auth (not client-credentials) is used on purpose: Spotify keeps tightening what
client-credentials apps in Development Mode may read, while a playlist you own or
follow stays readable with your own token.
"""
from __future__ import annotations

import base64
import hashlib
import os
import secrets
import urllib.parse
from dataclasses import dataclass
from pathlib import Path

import requests
from dotenv import load_dotenv

REDIRECT_URI = "http://127.0.0.1:8888/callback"
SCOPES = "playlist-read-private playlist-read-collaborative"
API = "https://api.spotify.com/v1"


@dataclass
class Track:
    uri: str
    id: str
    name: str
    artists: str
    album: str
    year: str
    duration_ms: int


def _access_token() -> str:
    resp = requests.post(
        "https://accounts.spotify.com/api/token",
        data={
            "grant_type": "refresh_token",
            "refresh_token": os.environ["SPOTIFY_REFRESH_TOKEN"],
            "client_id": os.environ["SPOTIFY_CLIENT_ID"],
        },
        timeout=20,
    )
    resp.raise_for_status()
    return resp.json()["access_token"]


def playlist_tracks(playlist_id: str) -> list[Track]:
    token = _access_token()
    headers = {"Authorization": f"Bearer {token}"}
    # /items replaced /tracks (which now returns 403 for Development Mode apps)
    url = f"{API}/playlists/{playlist_id}/items?limit=100"
    tracks: list[Track] = []
    while url:
        resp = requests.get(url, headers=headers, timeout=20)
        resp.raise_for_status()
        page = resp.json()
        for item in page["items"]:
            t = item.get("item") or item.get("track")
            if not t or t.get("type") != "track" or t.get("is_local"):
                continue
            tracks.append(
                Track(
                    uri=t["uri"],
                    id=t["id"],
                    name=t["name"],
                    artists=", ".join(a["name"] for a in t["artists"]),
                    album=t["album"]["name"],
                    year=(t["album"].get("release_date") or "")[:4],
                    duration_ms=t["duration_ms"],
                )
            )
        url = page.get("next")
    return tracks


_PENDING = Path(__file__).resolve().parent.parent / "cache" / "spotify_login_pending.json"


def login_main() -> None:
    """One-time Spotify login, in two steps that don't need an open terminal in between:

      radiogen-spotify-login              prints a link (and remembers this attempt on disk)
      radiogen-spotify-login '<address>'  finishes it: pass the address the browser landed on

    The refresh token is written into .env; it is never printed.
    """
    import json
    import sys

    env_path = Path(__file__).resolve().parent.parent / ".env"
    load_dotenv(env_path)
    client_id = os.environ.get("SPOTIFY_CLIENT_ID", "").strip()
    if not client_id:
        raise SystemExit(f"Set SPOTIFY_CLIENT_ID in {env_path} first.")

    if len(sys.argv) < 2:
        verifier = secrets.token_urlsafe(64)
        challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).rstrip(b"=").decode()
        state = secrets.token_urlsafe(16)
        _PENDING.parent.mkdir(exist_ok=True)
        _PENDING.write_text(json.dumps({"verifier": verifier, "state": state}))
        _PENDING.chmod(0o600)
        params = {
            "client_id": client_id, "response_type": "code", "redirect_uri": REDIRECT_URI, "scope": SCOPES,
            "code_challenge_method": "S256", "code_challenge": challenge, "state": state,
        }
        print("Open this link, log in and click Agree:\n")
        print("https://accounts.spotify.com/authorize?" + urllib.parse.urlencode(params))
        print("\nThe browser then shows an error page at 127.0.0.1:8888 (expected). Copy that full address and run:")
        print("  radiogen-spotify-login '<the address>'")
        return

    if not _PENDING.exists():
        raise SystemExit("No login in progress: run radiogen-spotify-login without arguments first.")
    pending = json.loads(_PENDING.read_text())
    q = urllib.parse.parse_qs(urllib.parse.urlparse(sys.argv[1].strip()).query)
    if "error" in q:
        raise SystemExit(f"Spotify returned an error: {q['error'][0]}")
    if q.get("state", [""])[0] != pending["state"] or "code" not in q:
        raise SystemExit("That address doesn't belong to the latest link (state mismatch or no code). Start again.")

    resp = requests.post(
        "https://accounts.spotify.com/api/token",
        data={
            "grant_type": "authorization_code", "code": q["code"][0], "redirect_uri": REDIRECT_URI,
            "client_id": client_id, "code_verifier": pending["verifier"],
        },
        timeout=20,
    )
    if resp.status_code != 200:
        raise SystemExit(f"Token exchange failed ({resp.status_code}): {resp.text[:300]}")
    token = resp.json()["refresh_token"]
    _PENDING.unlink()

    lines = env_path.read_text().splitlines() if env_path.exists() else []
    lines = [ln for ln in lines if not ln.startswith("SPOTIFY_REFRESH_TOKEN=")]
    lines.append(f"SPOTIFY_REFRESH_TOKEN={token}")
    env_path.write_text("\n".join(lines) + "\n")
    env_path.chmod(0o600)
    print(f"Done: refresh token saved in {env_path}.")
