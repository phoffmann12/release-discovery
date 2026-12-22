# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

A self-hosted notifier: Spotify taste → rock/metal genre gate → new releases on Metal
Archives and concerts on Eventim → notification (ntfy and/or the Android companion app).
Two parts: the Python service (`main.py`, `api.py`) and the Android app (`android/`).
All logic lives in the service; the app only displays and steers.

## Commands

Service (Python 3, deps in `requirements.txt`: requests, curl-cffi, spotipy):

```bash
python main.py selftest          # the test suite: offline asserts, no credentials needed
python main.py once              # one real cycle (needs .env + cached Spotify token)
python main.py genre "Artist"    # genre-gate verdict + MusicBrainz tags for an artist (no key)
python main.py similar "Artist"  # ListenBrainz similar artists, scaled 0-1
python main.py auth              # one-time Spotify login
python main.py run               # loop forever; also starts the API if API_TOKEN is set
python tools/api_fixture.py      # API with canned data on :8787, token "sekrit"; SIGUSR1 adds a match
```

There is no test runner or linter; `selftest()` at the bottom of `main.py` is one function
of asserts — add cases there. On a machine without Python (NixOS):

```bash
nix-shell -p 'python3.withPackages (p: [p.requests p.curl-cffi p.spotipy])' --run 'python3 main.py selftest'
```

Android app (Kotlin + Compose; `android/shell.nix` provides SDK 35, JDK 17, Gradle):

```bash
cd android
nix-shell --run 'gradle assembleDebug'      # → app/build/outputs/apk/debug/app-debug.apk
RD_TEST_URL=http://127.0.0.1:8787 nix-shell --run 'gradle testDebugUnitTest'   # needs the fixture running
RD_TEST_URL=http://127.0.0.1:8787 nix-shell --run 'gradle testDebugUnitTest --tests "*ApiTest.<method>"'
```

`ApiTest` talks to a live server and needs `RD_TEST_URL` pointing at the fixture.
`buildToolsVersion` is pinned to match `shell.nix` because the nix SDK is read-only — bump
both together.

## Conventions

- **`CONTEXT.md` is the glossary — use its terms exactly, in code, docs and API.** In
  particular **Feed** means a source (release feed / concert feed); the list the app shows
  is the **Match list** (`/api/matches`), never "feed".
- **One ADR per decision** in `docs/adr/NNNN-*.md`. A change that makes or reverses a
  design decision gets a new ADR, plus README and glossary updates.
- Docs and code are English; the app's UI strings are German.
- Every env var must be added in three places: `.env.example`, `portainer-stack.yml`
  (explicit `${VAR}` passthrough — nothing reaches the container otherwise) and README.

## Architecture

### Service cycle (`main.py`)

`run_loop` → `cycle(con)` every few hours, or immediately when `WAKE` is set by the API:

1. `refresh_taste_if_stale` — Spotify artists (`fetch_taste`) plus allow-overrides, passed
   through `genre_gate`; then ListenBrainz similar artists (`fetch_similar`), reduced by
   `high_confidence` and gated again. Both resolve artists to MusicBrainz ids via
   `artist_infos` (ADR-0013): Spotify link first (100 per request), name search last —
   MusicBrainz sheds search load, so never add per-artist searches to a hot path.
   Results are cached in `kv` and mirrored to the `artists` table with their verdicts. A change of `Cfg.taste_sig` (any setting that
   affects the sets) forces a refresh.
2. `run_releases` (Metal Archives via `curl_cffi` Chrome impersonation, ~1 req/s; once a
   silent 90-day `backfill_releases`) and
   `run_concerts` (Eventim's undocumented search API, per city). Each matches against the
   taste and similar sets, records matches in `items`, and announces those not in `seen`
   through `_announce`, which applies `NOTIFY_FILTER` (ADR-0014) and bundles 4+ of one
   scan into one message (ADR-0019; the app's `Push.kt` bundles the same way).
   Metal Archives matches go through `Namesakes` (ADR-0020): a name match is vetoed
   when MusicBrainz links the artist to other MA band pages; unknown = kept.
3. `sync_spotify` — first the Spotify half of the release feed (`spotify_releases`,
   ADR-0018: 100 artists per cycle by `spotify.checked`, two requests each; Releases are
   deduped across sources by `release_key`), then Spotify ids for Discovery artists (one
   track search each, cached in `spotify`, ADR-0015), then the Release playlist: an album search + its tracks per
   Release of the last 90 days, cached in `spotify_albums` (ADR-0017). Never raises.

Things that are easy to break:

- **Silent seeding.** The first scan of a feed — and of a newly added concert city —
  records everything as seen without notifying. Seeded items must not be marked `notified`.
- **Genre gate** (ADR-0010): MusicBrainz tags (votes scaled to top = 100) are
  classified by substring keyword in the order look-alike → allow → block. An artist passes iff its strongest allow tag is
  ≥ `GENRE_MIN_WEIGHT` and ≥ its strongest block tag. **Untagged** artists pass for
  releases only, never concerts. mbid + tags are cached 30+ days in `mb`, similar
  lists 7+ days in `lb_similar`.
- **Source failures** go through `_retry` (transient: 503/429/timeouts) and `_Breaker`
  (25 failed requests in a row → `SourceDown`, refresh abandoned, `taste_error`
  reported). Don't swallow `SourceDown` — it is the only alarm for a dead source.
- **Overrides** beat the gate: allow joins the taste set at refresh time; block is applied
  at match time so it takes effect without a refresh, and `rd_blocked` in `api.py` drops
  the matches it took away from the Match list on read (ADR-0016).
- **Failure isolation.** A failing feed alerts once and must never block the other feed;
  Spotify auth failure keeps scanning on the last known taste.
- **Spotify scopes.** spotipy writes the scope it *requested* into the cached token on
  every refresh and rejects a token lacking it. `_oauth()` therefore requests exactly
  what the cached token holds; only `auth` asks for more (`PLAYLIST_SCOPE`). Never add
  a scope to `SCOPES` — it would lock out every existing token. Spotify's February
  2026 API has no artist top tracks, no popularity, search limit 10, and playlist
  writes via `/me/playlists` + `/playlists/{id}/items` (spotipy's `_post`/`_put`).
- **`notify()`** returns True when no ntfy topic is configured (ADR-0012): an item counts
  as announced once handed to the configured channels. `require_env` demands `NTFY_TOPIC`
  or `API_TOKEN`.

### Settings

`SETTINGS` in `main.py` declares each runtime-tunable key with its type; the env var is
the default, a value saved through the API (`kv["settings"]`) overrides it. `cycle` calls
`Cfg.apply` each time, so changes take effect on the next cycle without a restart. A new
tunable needs a `SETTINGS` entry, `coerce_setting` support, and (if it changes the taste
or similar sets) inclusion in `Cfg.taste_sig`.

### State (SQLite, `/data` volume)

Autocommit + WAL because the API threads and the cycle share the file. Tables: `seen`
(dedup; a concert's identity is date + city + headliner, not the Eventim product id),
`kv`, `mb`, `lb_similar`, `items` (the Match list; `hidden` = swiped away in the app),
`overrides`, `artists`, `spotify` (Spotify artist id per artist key), `spotify_albums`
(Spotify album + playlist tracks per Release), `ma_links` (Metal Archives band ids per
mbid, for telling namesakes apart, ADR-0020). Schema
changes are done as in-place `ALTER` migrations inside `db()`.

### Companion API (`api.py`, ADR-0011)

Stdlib `ThreadingHTTPServer`, bearer token on every route, off unless `API_TOKEN` is set.
Route list is in the module docstring. It is plain HTTP by design — home network/VPN only.
`api.start(m)` receives the `main` module and calls back into it; `tools/api_fixture.py`
drives the same handlers with canned data, so keep it in step with route changes.

`items.notified_at` is the cursor for the app's notifications: `GET /api/matches?since=`
returns what was announced after that moment, oldest first. `record_item` sets it only on
the transition to notified.

### Android app (`android/app/src/main/java/.../releasediscovery/`)

Single activity, four tabs (Funde / Künstler / Filter / Status). `Api.kt` is the whole
client (HttpURLConnection + org.json, no third-party HTTP/JSON libs) and the only place
that knows the wire format; `AppViewModel.kt` holds all state. `Push.kt` is a WorkManager
job polling `matches?since=` every 15 min and posting Android notifications (ADR-0012) —
there is no server push. Connection URL + token live in SharedPreferences `connection`.

## Deployment

A Portainer stack builds the image from the GitHub repo (`portainer-stack.yml`, not
`docker-compose.yml`, which is for local use with `.env`). Nothing is live until it is
pushed and the stack is redeployed with an image rebuild. A new top-level Python file must
be added to the `COPY` line in the `Dockerfile`.
