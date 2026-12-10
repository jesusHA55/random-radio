# GTA Radio

A GTA-style car radio for Android and Android Auto. Music comes from Spotify; each station has a
caricatured host who introduces songs, reads fake ads, riffs on the day's news and reacts to the
Mosa Capital portfolio.

Private project for a handful of people, sideloaded. Not for the Play Store: Spotify's developer
rules and Android Auto's review rules both rule that out.

## How it works

```
 Raspberry Pi (daily)                          Phone / Android Auto
 ┌──────────────────────────────┐              ┌──────────────────────────────────────┐
 │ generator/  (Python)         │              │ android/  (Kotlin, Media3)           │
 │  Spotify playlists ─┐        │   dist/      │  RadioService (MediaLibraryService)  │
 │  News RSS ──────────┼► Claude ├─► manifest ─►│   ├ StationEngine: intro→song→outro  │
 │  Portfolio JSON ────┘  writes │   + mp3s    │   │   →break (ad/news/portfolio/ID)  │
 │         lines → ElevenLabs   │  (any HTTPS  │   ├ Spotify App Remote: plays songs  │
 │                  voices them │    host)     │   └ ExoPlayer: plays host clips      │
 └──────────────────────────────┘              └──────────────────────────────────────┘
```

- **Songs play in the Spotify app.** This app only sends it commands (App Remote SDK). Spotify is
  paused while the host talks and resumed afterwards, so the two never overlap.
- **Per-song intros and outros** are written once per track and cached. Only new songs added to a
  playlist cost anything.
- **Daily material** (station IDs, ads, news, portfolio, time-of-day greetings) is rewritten every day.
- In Android Auto, the stations appear as a list. Next/previous turn the dial to the neighbouring
  station; the **Skip** button skips the current song or segment.

## 1. Accounts you need

| What | Why |
|---|---|
| Spotify **Premium** (everyone listening) | The App Remote SDK only works with Premium |
| Spotify developer app: [developer.spotify.com/dashboard](https://developer.spotify.com/dashboard) | API access. Add each friend's Spotify email under *User Management* (Development Mode only allows a few users) |
| GitHub (private repo) | Builds the APK in the cloud |
| Tailscale (you + each friend) | Private access to the Pi from the phones |
| [OpenRouter](https://openrouter.ai/keys) API key | Writes the host scripts (Claude Opus 5.5 by default) |
| [ElevenLabs](https://elevenlabs.io) | Host voices for lines voiced once (songs, IDs, greetings). The free plan (10k credits/month) is enough with a Turbo model. Daily segments use a free local voice (Kokoro) on the Pi |

In the Spotify app settings:
- Redirect URIs: `http://127.0.0.1:8888/callback` (generator) and `gtaradio://callback` (phone app)
- Android package: `com.gtaradio`, plus the SHA-1 of the signing key (see section 3)

## 2. Generator + content server (Raspberry Pi)

The Pi runs the build every morning at 05:40 and serves `generator/dist/` to the phones.
Use 64-bit Raspberry Pi OS; the generator only makes API calls, so any Pi 3/4/5 copes.

```bash
git clone <your private repo> gta-radio && cd gta-radio
bash deploy/rpi/setup.sh        # installs uv + deps, the daily systemd timer, and tailscale serve
nano generator/.env             # OPENROUTER_API_KEY, Spotify, ElevenLabs
nano generator/config/stations.yaml
```

**Spotify refresh token** (once): on the Pi, `cd ~/random-radio/generator && ~/.local/bin/uv run radiogen-spotify-login`
prints a link. Open it on any computer, approve, and copy the address the browser lands on (an error page at
`127.0.0.1:8888`, which is expected). Then run `~/.local/bin/uv run radiogen-spotify-login '<that address>'`.
The token is saved to `.env`.

**Portfolio:** `PORTFOLIO_SOURCE=oploc:~/opportunity-locator` (the default) reads the Mosa Capital
figures straight from the opportunity-locator app, using its own read-only summary (`python -m oploc.home`,
which never touches the network or IBKR). That gives each book's day and since-start return vs its
benchmark, the market-cycle reading, and the daily market rundown for US, EU and JP.
A JSON file or URL also works (shape: `data/portfolio.example.json`).

Test runs:

```bash
cd generator
uv run radiogen --mock      # offline, no API calls
uv run radiogen --dry-run   # real scripts in dist/manifest.json, no voicing: read them before paying for audio
sudo systemctl start radiogen && journalctl -u radiogen -f   # the real thing, as the timer runs it
```

### Serving the content

[Tailscale](https://tailscale.com) is the recommended way. The Pi isn't exposed to the internet, there's
no port forwarding, and you get HTTPS for free.
1. Install Tailscale on the Pi (`curl -fsSL https://tailscale.com/install.sh | sh && sudo tailscale up`)
   before running `setup.sh`, so the script can run `tailscale serve`.
2. Install the Tailscale app on each phone. Friends use their own Tailscale accounts: in the admin console,
   **Share** the Pi machine with them (free, and they only see the Pi).
3. In GTA Radio, set the content URL to `https://<pi-name>.<your-tailnet>.ts.net/radio`. No token is needed.

Phones only contact the Pi during the daily sync, and the clips are stored on the phone. While driving,
only Spotify needs the network.

## 3. Android app (built on GitHub, no Android SDK needed locally)

GitHub Actions builds the APK on every push to `main` (`.github/workflows/android-apk.yml`).
Use a **private** repository.

One-time, on any machine with Java (`keytool`):

```bash
keytool -genkeypair -keystore radio.keystore -alias radio -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=GTA Radio"
keytool -J-Duser.language=en -list -v -keystore radio.keystore -alias radio | grep SHA1   # paste into the Spotify dashboard
gh secret set KEYSTORE_B64 < <(base64 -i radio.keystore)
gh secret set KEYSTORE_PASSWORD                            # the password you chose
gh secret set SPOTIFY_CLIENT_ID
```

Keep `radio.keystore` somewhere safe (not in the repo). Every build is signed with it, so the SHA-1
registered with Spotify stays valid and updates install over the old app.

Then, on each phone, open
**https://github.com/jesusHA55/random-radio/releases/download/latest/gta-radio.apk**
(always the newest signed build) and allow "install unknown apps" when asked.
The APK holds no secrets; without your Spotify allow-list and tailnet it can't do anything.

In the app: enter the content URL, tap **Save & sync now**, tap **Connect Spotify**, pick a station.

Android Auto: in the Android Auto app settings, tap *Version* repeatedly to enable developer mode, then in
⋮ → *Developer settings* turn on **Unknown sources**. GTA Radio then shows up as a media app.

## Known risks / TODO

- **Android Auto vs Spotify's own session**: when Spotify starts playing, Android Auto may switch
  its now-playing screen to Spotify. This needs testing in a car or the Desktop Head Unit first.
- The App Remote SDK must be authorised once from the phone (Connect Spotify); the car can't show that screen.
- Clips are dry TTS. An ffmpeg pass (radio EQ, light compression, jingles under station IDs) would sell the effect.
- Show a notice in the app when the last sync is stale (Pi down or off the tailnet).
