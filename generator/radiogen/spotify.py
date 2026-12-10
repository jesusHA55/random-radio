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
    url = f"{API}/playlists/{playlist_id}/tracks?limit=100"
    tracks: list[Track] = []
    while url:
        resp = requests.get(url, headers=headers, timeout=20)
        resp.raise_for_status()
        page = resp.json()
        for item in page["items"]:
            t = item.get("track")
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


def login_main() -> None:
    """Run once. Prints a link; you approve in any browser, paste back the address it lands on,
    and the refresh token is written into .env for you. Works over plain SSH (no tunnel needed)."""
    env_path = Path(__file__).resolve().parent.parent / ".env"
    load_dotenv(env_path)
    client_id = os.environ.get("SPOTIFY_CLIENT_ID", "").strip()
    if not client_id:
        raise SystemExit(f"Set SPOTIFY_CLIENT_ID in {env_path} first.")
    verifier = secrets.token_urlsafe(64)
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).rstrip(b"=").decode()
    state = secrets.token_urlsafe(16)
    params = {
        "client_id": client_id,
        "response_type": "code",
        "redirect_uri": REDIRECT_URI,
        "scope": SCOPES,
        "code_challenge_method": "S256",
        "code_challenge": challenge,
        "state": state,
    }
    url = "https://accounts.spotify.com/authorize?" + urllib.parse.urlencode(params)
    print(
        "\n1. Open this link in a browser on your computer (copy all of it, it's one long line):\n\n"
        f"{url}\n\n"
        "2. Log in to Spotify and click Agree.\n"
        "3. The browser then shows an error page like \"This site can't be reached\". That's expected.\n"
        "   Copy the FULL address from the address bar (it starts with http://127.0.0.1:8888/callback?code=)\n"
    )
    while True:
        pasted = input("4. Paste that address here and press Enter: ").strip()
        q = urllib.parse.parse_qs(urllib.parse.urlparse(pasted).query)
        if "error" in q:
            raise SystemExit(f"Spotify returned an error: {q['error'][0]}")
        if q.get("state", [""])[0] != state or "code" not in q:
            print("   That doesn't look like the right address (missing code, or it's from an older attempt). Try again.")
            continue
        break

    resp = requests.post(
        "https://accounts.spotify.com/api/token",
        data={
            "grant_type": "authorization_code",
            "code": q["code"][0],
            "redirect_uri": REDIRECT_URI,
            "client_id": client_id,
            "code_verifier": verifier,
        },
        timeout=20,
    )
    if resp.status_code != 200:
        raise SystemExit(f"Token exchange failed ({resp.status_code}): {resp.text[:300]}")
    token = resp.json()["refresh_token"]

    lines = env_path.read_text().splitlines() if env_path.exists() else []
    lines = [ln for ln in lines if not ln.startswith("SPOTIFY_REFRESH_TOKEN=")]
    lines.append(f"SPOTIFY_REFRESH_TOKEN={token}")
    env_path.write_text("\n".join(lines) + "\n")
    print(f"\nDone: refresh token saved in {env_path}. You never need to do this again.")
