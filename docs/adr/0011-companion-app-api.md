# ADR-0011: A companion Android app, served by an HTTP API in the notifier

## Status
Accepted (2026-12-20)

## Context
The notifier was push-only and configured only through container env vars. Two things
were missing: a place to look at what was matched (a push that is swiped away is gone,
and silently seeded items never produced one), and a way to steer the genre gate
(ADR-0010) without redeploying — the gate is a heuristic, and the practical fix for a
wrong verdict is "allow this band" or "block this band", decided on the phone the moment
the wrong push arrives.

## Decision
The notifier serves a small **HTTP + JSON API** (`api.py`, stdlib `http.server`, no new
dependency), and an Android app in `android/` is its only client. The notifier stays
the only place with logic; the app shows and steers.

- **Off unless `API_TOKEN` is set.** Every route needs `Authorization: Bearer <token>`.
  The API can change what the service does, so it never runs unauthenticated.
- **Settings live in the state DB, env vars are the defaults.** The app may change the
  keys listed in `SETTINGS` (`main.py`): feeds on/off, concert cities, the genre gate
  lists and weight, the similarity thresholds. A saved value overrides the env var; a
  reset removes the override. Credentials and infrastructure (Spotify, Last.fm, ntfy,
  DB path, scan interval) stay env-only.
- **Overrides** per artist: *allow* (always rock/metal — and followed even if Spotify
  doesn't know the artist) or *block* (never matches). A block applies at match time and
  is immediate; an allow, or lifting an override, changes who is in the Taste set and
  forces a taste refresh.
- **Matches are recorded.** Every matched Release/Concert is stored on first sight
  (`items` table) with whether a Notification went out, so the app can list them — the
  silently seeded ones included. The verdict of every artist is stored too (`artists`
  table), dropped ones included: that is where you go to un-drop one.
- **Saving wakes the loop.** A settings or override change cuts the sleep between
  cycles short; a changed gate/similarity setting changes `taste_sig`, which makes that
  cycle rebuild the Taste and Similar sets.
- **A city added later is seeded silently**, like a first run, instead of pushing its
  whole lookahead window.
- Pushes still go through ntfy (ADR-0005). The app does not receive notifications.

## Consequences
- The API thread and the scan loop share the SQLite file. Connections are autocommit +
  WAL so a cycle that spends minutes in Last.fm calls never holds a write lock; the
  taste refresh, the one multi-statement update, runs in an explicit transaction.
- **Cleartext HTTP.** Fine on the home network or over a VPN; the port must not be
  published to the internet. The app sets `usesCleartextTraffic` for this reason.
- With the API on, the container may run with both feeds off (the app can switch one on
  later); without it, that is still a startup error (ADR-0009).
- The effective configuration is no longer readable from the stack file alone —
  `GET /api/settings` reports values, env defaults and which keys are overridden.
- Allowing a band costs a full taste refresh (minutes). Accepted: it is rare, and
  several changes made in a row collapse into one refresh.

## Alternatives considered
- **Standalone app, no server** — Metal Archives needs Chrome TLS impersonation
  (ADR-0003), which has no straightforward Android equivalent, and a phone is a poor
  place for a 6-hourly scrape.
- **A web UI instead of an app** — less to build and install, but the request was an
  app; the API would serve one unchanged.
- **FastAPI/Flask** — a framework and its dependencies for nine routes.
