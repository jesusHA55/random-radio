# GTA Radio

A GTA-style car radio for Android and Android Auto. Music comes from Spotify; each station has a
caricatured host who introduces songs, reads fake ads, riffs on the day's news and reacts to the
Mosa Capital portfolio.

Private project for a handful of people, sideloaded. Not for the Play Store: Spotify's developer
rules and Android Auto's review rules both rule that out.

## How it works

```
 Mac (daily)                                   Phone / Android Auto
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
| Claude API access | Writes the host scripts |
| [ElevenLabs](https://elevenlabs.io) | Host voices. Pick or design one voice per host |

In the Spotify app settings:
- Redirect URIs: `http://127.0.0.1:8888/callback` (generator) and `gtaradio://callback` (phone app)
- Android package: `com.gtaradio`, plus the SHA-1 of your signing key
  (`keytool -list -v -keystore ~/.android/debug.keystore -alias androiddebugkey -storepass android`)

## 2. Generator

```bash
cd generator
cp .env.example .env            # fill in Spotify + ElevenLabs keys
ant auth login                  # or set ANTHROPIC_API_KEY in .env
uv run radiogen-spotify-login   # once: prints SPOTIFY_REFRESH_TOKEN for .env
```

Edit `config/stations.yaml`: set a `playlist_id` and `voice_id` for each station and tweak the personas.
For portfolio bits, put the data in `data/portfolio.json` (same shape as `portfolio.example.json`)
or point `PORTFOLIO_SOURCE` at a URL.

```bash
uv run radiogen --mock      # offline test of the pipeline, no API calls
uv run radiogen --dry-run   # real scripts in dist/manifest.json, no voicing: read them before paying for audio
uv run radiogen             # full build → dist/
```

Then publish `dist/` anywhere the phones can reach over HTTPS. The app sends an optional
`Authorization: Bearer <token>` header, so a private bucket or server works.
**Don't use a public site:** the clips include portfolio commentary.

## 3. Android app

1. Install Android Studio and open the `android/` folder.
2. Download the Spotify App Remote `.aar` from
   [github.com/spotify/android-sdk/releases](https://github.com/spotify/android-sdk/releases) into `android/app/libs/`.
3. `cp local.properties.example local.properties` and set `spotify.clientId`.
4. Run it on the phone. In the app: enter the content URL, tap **Save & sync now**, tap **Connect Spotify**, pick a station.
5. Android Auto: in the Android Auto app settings, tap *Version* repeatedly to enable developer mode, then
   in ⋮ → *Developer settings* turn on **Unknown sources**. GTA Radio then shows up as a media app.

## Known risks / TODO

- **Android Auto vs Spotify's own session**: when Spotify starts playing, Android Auto may switch
  its now-playing screen to Spotify. This needs testing in a car or the Desktop Head Unit first.
- The App Remote SDK must be authorised once from the phone (Connect Spotify); the car can't show that screen.
- Clips are dry TTS. An ffmpeg pass (radio EQ, light compression, jingles under station IDs) would sell the effect.
- Schedule the daily build (cron/launchd, or a GitHub Action with secrets) and the upload of `dist/`.
