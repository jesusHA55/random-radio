"""Spotify Web API access: one-time login (Authorization Code + PKCE) and playlist reads.

User auth (not client-credentials) is used on purpose: Spotify keeps tightening what
client-credentials apps in Development Mode may read, while a playlist you own or
follow stays readable with your own token.
"""
from __future__ import annotations

import base64
import hashlib
import http.server
import os
import secrets
import urllib.parse
import webbrowser
from dataclasses import dataclass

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
    """Run once: opens the browser, catches the redirect, prints the refresh token."""
    load_dotenv()
    client_id = os.environ["SPOTIFY_CLIENT_ID"]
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
    result: dict[str, str] = {}

    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self):  # noqa: N802
            q = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)
            if q.get("state", [""])[0] == state and "code" in q:
                result["code"] = q["code"][0]
                body = b"Spotify login done. You can close this tab."
            else:
                body = b"Login failed (state mismatch or missing code)."
            self.send_response(200)
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *args):
            pass

    server = http.server.HTTPServer(("127.0.0.1", 8888), Handler)
    url = "https://accounts.spotify.com/authorize?" + urllib.parse.urlencode(params)
    webbrowser.open(url)
    print(f"Open this link in your browser (over SSH, use `ssh -L 8888:127.0.0.1:8888 …`):\n\n{url}\n")
    print("Waiting for Spotify login…")
    while "code" not in result:
        server.handle_request()

    resp = requests.post(
        "https://accounts.spotify.com/api/token",
        data={
            "grant_type": "authorization_code",
            "code": result["code"],
            "redirect_uri": REDIRECT_URI,
            "client_id": client_id,
            "code_verifier": verifier,
        },
        timeout=20,
    )
    resp.raise_for_status()
    print("\nAdd this line to generator/.env:\n")
    print(f"SPOTIFY_REFRESH_TOKEN={resp.json()['refresh_token']}")
