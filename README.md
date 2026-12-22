# Metal release notifier

Pushes an [ntfy](https://ntfy.sh) notification for new metal releases on
[Metal Archives](https://www.metal-archives.com/) — and new rock and metal releases
on Spotify — that match your Spotify taste —
both bands you already listen to and high-confidence similar bands. Only **rock and
metal** artists count: everything else in your Spotify is filtered out by a
[genre gate](#genre-gate-rock--metal-only). Optionally does
the same for **upcoming concerts** near you, from Eventim (see
[Concerts](#concerts-optional)).

Design + decisions: [`CONTEXT.md`](CONTEXT.md) (glossary) and
[`docs/adr/`](docs/adr/) (why each choice was made).

## What you need first

1. **Spotify app** — <https://developer.spotify.com/dashboard> → *Create app*.
   Add redirect URI `http://127.0.0.1:8888/callback`. Copy the Client ID + Secret.
2. **ntfy** — install the app (iOS/Android/web), pick an unguessable topic name,
   and subscribe to it. That topic string is your `NTFY_TOPIC`. Optional if you use
   the [companion app](#companion-app-optional) for notifications instead.

## Setup

```bash
cp .env.example .env      # fill in the 4 required values
docker compose build
docker compose run --rm notifier auth   # one-time Spotify login (paste redirect URL)
docker compose up -d                     # runs forever, scans every 6h
docker compose logs -f                   # watch it
```

The first scan **seeds silently** — it records everything currently listed and
only pings you about releases that appear *after* that. You'll get one "started"
notification confirming how many artists it's tracking.

## Deploy on Portainer

Two things differ from the local flow: secrets go in Portainer's env-var fields
(not a `.env` file), and the one-time Spotify login is done from Portainer's
container console.

**1. Add the stack from this repo.** Portainer → **Stacks → Add stack →
Repository**:
- Repository URL: `https://github.com/phoffmann12/release-discovery`
- If the repo is **private**, toggle **Authentication** on and enter your GitHub
  username + a Personal Access Token with read access to the repo.
- Reference: `refs/heads/main`
- Compose path: **`portainer-stack.yml`** (not `docker-compose.yml` — that one is
  for local use and expects a `.env` file). Portainer builds the image from the
  repo's Dockerfile.

**2. Environment variables.** In the stack's **Environment variables** section add
the required values — `SPOTIFY_CLIENT_ID`, `SPOTIFY_CLIENT_SECRET`, `NTFY_TOPIC`
(or `API_TOKEN` for the companion app). (`portainer-stack.yml` reads them via `${...}`;
no secret lives in the repo.) Then **Deploy the stack**.

**3. One-time Spotify login.** After the stack is up it'll ping your ntfy topic
"Spotify re-auth needed" (no token yet). In Portainer → **Containers →** the
notifier → **Console** → connect with `/bin/sh`, then:

```sh
python main.py auth
```

Open the printed URL, approve, and copy the FULL `127.0.0.1:8888/callback?...`
URL your browser lands on (it won't load — that's fine, you only need the URL) and
paste it back. The token is written to the `metal-data` volume. **Recreate/restart
the container** so it picks the token up immediately; the first scan then seeds
silently and you're live. Same console command handles the ~6-monthly re-auth.

> The `http://127.0.0.1:8888/callback` redirect URI just has to be registered in
> your Spotify app and match `SPOTIFY_REDIRECT_URI` (the default). Nothing actually
> listens on that port — you're only harvesting the code from the URL.

**Prefer the API?** [`deploy-portainer.sh`](deploy-portainer.sh) does steps 1–2
over the Portainer API instead of the UI (needs `curl` + `jq`; see the env vars
in its header). The one-time Spotify login (step 3) is still manual.

## Concerts (optional)

Turn on concert notifications by setting **`CONCERT_CITIES`** (comma-separated) in
your `.env` (local) or the stack's env-var section (Portainer). It reuses the same
taste + similar-band sets: you get a push when one of your bands — or a
high-confidence similar band — plays one of those cities.

```bash
CONCERT_CITIES=Bochum,Dortmund,Essen,Oberhausen,Köln
```

- **"Near me" is a list of cities, not a radius.** Concert data comes from
  Eventim's public search API, whose location filter is city-based (ADR-0008), and
  its event coordinates are only city-accurate — so list your city plus the
  neighbours you'd actually travel to, in **German spelling** (`Köln`, `München`).
- Leave `CONCERT_CITIES` unset and the feature is **off** — nothing else changes.
- Enabling it **seeds silently** once (like the release scan): it records the shows
  currently listed and only pings you about ones that appear afterwards. You get one
  "Concert tracking on" confirmation.
- Tune with `CONCERT_LOOKAHEAD_DAYS` (default 180). Outside Germany, point
  `EVENTIM_WEB_ID` at another storefront (`web__eventim-at`, `web__eventim-ch`) —
  though coverage is best in DE. See `.env.example` for all knobs.
- Eventim's API is undocumented/reverse-engineered, so it can break if they change
  it; a scan failure alerts once and never blocks the release scan (ADR-0008).

### Concerts only, no releases

Set **`RELEASES_ENABLED=false`** alongside `CONCERT_CITIES` and you get concert
pushes and nothing else — Metal Archives is never scanned (ADR-0009):

```bash
RELEASES_ENABLED=false
CONCERT_CITIES=Bochum,Dortmund,Essen,Oberhausen,Köln
```

Spotify is still required and the taste still refreshes on schedule: concert
matching runs against the same taste + similar-band sets. Setting it false with no
`CONCERT_CITIES` notifies about nothing, so the container exits and tells you.

Switching releases back on later seeds silently once (like a fresh install) rather
than firing everything in the window at you.

## Genre gate (rock & metal only)

Your Spotify library contains more than rock and metal, and Eventim lists everything.
So every artist — yours and the similar ones — is checked against its MusicBrainz tags
first (ADR-0010, ADR-0013): it passes only if rock/metal is its **dominant** genre, i.e. its
strongest rock/metal tag is a real one and no other genre (pop, hip-hop, electronic,
schlager, …) outweighs it. On by default.

```bash
python main.py genre "Electric Callboy" "Taylor Swift"   # tags + PASS/DROP, no key needed
python main.py similar "Ghost"                          # ListenBrainz similar artists, scaled 0-1
```

- Tags and similar artists come from MusicBrainz and ListenBrainz — free, no API key
  (Last.fm made its API Pro-only in December 2026, ADR-0013). Artists are found via
  their Spotify link on MusicBrainz, 100 per request; only artists without one are
  searched by name, which is slow while MusicBrainz is busy. The first taste refresh
  therefore takes minutes to a few hours; tags are then cached for 30+ days, similar
  lists for 7+. MusicBrainz asks clients for a contact: set `MUSICBRAINZ_CONTACT` (a
  URL or e-mail) if you like, it goes into the User-Agent.
- If MusicBrainz or ListenBrainz keeps failing (25 requests in a row), the refresh
  stops, scanning carries on with the last taste, and you get one error notification. The log line `genre gate (taste): …`
  tells you how many artists passed, were untagged, or were dropped.
- Bands MusicBrainz has no tags for still produce **release** pushes (being on Metal
  Archives is proof enough) but never concert pushes.
- Too strict or too loose? Tune `GENRE_ALLOW` / `GENRE_BLOCK` / `GENRE_MIN_WEIGHT`
  (see `.env.example`); a change takes effect on the next cycle. `GENRE_FILTER=false`
  switches the gate off.

## Favorites, filters and Spotify

- **Favorite artists** are your Spotify top artists (last weeks, months and years;
  ADR-0014). The app marks their matches with a heart and can list only those.
- **`NOTIFY_FILTER`** decides which new matches are announced: `all` (default),
  `strong` (your bands plus discoveries similar to 3+ of them) or `favorites`. The
  others are still recorded and show up in the app. It can also be changed in the app
  under *Filter → Was gemeldet wird*.
- **Release playlist** (`RELEASE_PLAYLIST`, on by default; ADR-0017): a private
  Spotify playlist, "Release Discovery · Neue Releases". It holds two songs off every
  matched release (your bands and discoveries) that came out in the last 90 days,
  newest first, and is kept up to date every cycle. Intros under 90 seconds are skipped.
  An upcoming release joins once it is out and on Spotify; underground releases that
  never reach Spotify are left out. Writing playlists needs one more permission: run
  `python main.py auth` once more in the container console (as in step 3). Until then
  everything else runs as before and the app's *Status* tab says the playlist is waiting.
- The app's "auf Spotify" links open a band's Spotify page. For discoveries the
  service finds the band with a Spotify search (ADR-0015).

## Companion app (optional)

An Android app (`android/`) shows everything the service matched, shows why an artist
passed or failed the genre gate, and lets you steer it: allow or block single bands,
follow a band that isn't in your Spotify, edit the genre keywords, concert cities and
discovery thresholds. Design: ADR-0011.

**Service side.** Set **`API_TOKEN`** to a long random string (`openssl rand -hex 24`)
and publish port 8787 — both are already wired in `portainer-stack.yml`. Without a
token the API stays off. It speaks plain HTTP: keep it on your home network or a VPN,
don't forward the port from your router.

**App side.** Build the APK and install it:

```bash
cd android
nix-shell --run 'gradle assembleDebug'     # NixOS; elsewhere: Android SDK 35 + JDK 17 + Gradle 8
adb install app/build/outputs/apk/debug/app-debug.apk
```

On first start enter `http://<host>:8787` and the token. What you save in the app
overrides the env vars of the container; "reset" in the app goes back to them.

**Notifications from the app instead of ntfy** (ADR-0012). Switch on *Status →
Benachrichtigungen → Neue Funde melden*. The app then asks the service about every 15
minutes for newly announced releases and concerts and notifies you itself. It only
reaches the service on your home network or VPN — while you are away nothing is lost,
it all arrives once the phone is back. If that is enough for you, remove `NTFY_TOPIC`
from the stack and uninstall ntfy; keep both if you want pushes immediately and
everywhere (you then get each one twice).

**Many finds at once** (ADR-0019): when one scan finds 4 or more matches to announce —
typically a Friday, when Spotify releases come out — ntfy gets one message listing
them, and the app posts one notification ("6 neue Releases") instead of six.

In the *Funde* tab, the *Konzerte* chip sorts by date (soonest first) on its own;
switch *Nach Datum* off to see the newest finds first instead.

Develop against canned data instead of the real service:

```bash
python tools/api_fixture.py                                   # serves on :8787, token "sekrit"
cd android && RD_TEST_URL=http://127.0.0.1:8787 nix-shell --run 'gradle testDebugUnitTest'
```

## Notes

- **Spotify re-auth ~every 6 months.** Spotify expires refresh tokens; when that
  happens the bot pings your ntfy topic to re-run `... notifier auth`. It keeps
  scanning on your last-known taste until you do.
- **Bands with the same name** (ADR-0020): Metal Archives has four bands called
  Witchcraft. Where MusicBrainz links your band to its Metal Archives page, only that
  band's releases count; a namesake's are left out (and taken out of the list if they
  got in before). Bands MusicBrainz has no such link for are still matched by name.
- **Metal Archives has no API** and blocks bots — this reads its internal JSON
  endpoints via `curl_cffi` Chrome TLS impersonation (a plain browser user-agent
  gets 403'd) at ~1 req/s. It can break if MA changes its markup or tightens
  Cloudflare (ADR-0003). If scans start 403ing or "returned rows but none
  parsed", that's the cause.
- Tune discovery vs. noise via `SIMILAR_SCORE_MIN` / `SIMILAR_CONSENSUS` in `.env`.
- **Releases from Spotify** (ADR-0018): Metal Archives lists metal only, so every
  cycle also checks 100 of your bands on Spotify for new albums, singles and EPs —
  all of them every few days, your favorite artists daily. On Fridays, when most
  releases come out, your favorite artists and the bands that released something in
  the last year go first (ADR-0019). A band's first check
  only lists what it finds; after that, a release of the last 14 days is announced.
  Bands without MusicBrainz genre tags are left out, as for concerts. A release
  Metal Archives already brought in isn't listed twice.
- **Backfill:** once after this update, the Metal Archives releases of the last 90
  days are listed (not announced), so the Match list and the Release playlist don't
  start empty. Metal Archives is scanned from 3 days back (`MA_LOOKBACK_DAYS`) to 7
  days ahead (`NOTIFY_LEAD_DAYS`), so a short downtime or a late MA entry loses nothing.
- `python main.py inherit` (in the container console) previews an idea, changing
  nothing: which of your bands without genre tags would count as rock/metal if they
  took the genre of their similar artists.

## Dev

```bash
python main.py selftest   # asserts for normalize / parse / match / discovery filter
python main.py once       # single cycle (needs .env + a cached token)
```
