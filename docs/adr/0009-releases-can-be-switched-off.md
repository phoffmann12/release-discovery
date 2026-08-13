# ADR-0009: Releases can be switched off (concerts-only mode)

## Status
Accepted (2026-08-13)

## Context
Concerts arrived as an opt-in *supplement* to the release scan (ADR-0008): with
`CONCERT_CITIES` set you get both feeds, and with it unset you get releases only.
There was no way to get the other half — concerts without releases — even though
that is a reasonable way to run the tool: release pushes are the higher-volume
feed (every full-length, EP, single, demo, split, live, compilation and reissue in
the window, ADR-0006), and a user who only cares about who is playing nearby has
to mute the topic or drop the tool entirely.

## Decision
Add **`RELEASES_ENABLED`** (default `true`). Set it false and `cycle()` skips
`run_releases()` — Metal Archives is never fetched and no release notification is
sent — while `run_concerts()` runs as usual.

The taste refresh stays on the shared path in `cycle()`, before either feed. It is
not release-specific: concert matching uses the *same* taste and high-confidence
similar sets (ADR-0008), so Spotify and Last.fm are still needed and the Spotify
credentials stay required in `require_env()`.

Symmetry with `CONCERT_CITIES` is deliberate — both feeds are now independently
switchable by one env var, no new command or container.

## Consequences
- `RELEASES_ENABLED=false` with no `CONCERT_CITIES` would notify about nothing,
  which is a config mistake rather than a valid state. `require_env()` exits with
  that message instead of running a silent do-nothing loop.
- The two seed gates stay independent (`initialized` / `concerts_initialized`).
  In concerts-only mode `initialized` is never set, so switching releases back on
  later seeds silently once, exactly like a fresh install — it does not flood the
  lookback window. The reverse holds too.
- The empty-taste seed guard (review #8) had to be **duplicated into
  `run_concerts()`**. It lived only in the release path, and because that path
  aborted the whole cycle it also protected the concert seed. With releases off
  there is nothing in front, so a first run before `python main.py auth` would
  otherwise seed zero shows, set `concerts_initialized`, and then flood the whole
  lookahead window once auth worked.
- The release half of `cycle()` moved into `run_releases()`, mirroring
  `run_concerts()`. Behaviour is unchanged; the empty-taste abort is now its
  `False` return.
- Failure isolation is unchanged and still asymmetric: concert failures never
  raise into the cycle (ADR-0008), while a Metal Archives failure still aborts the
  cycle and alerts. In concerts-only mode that release path simply never runs, so
  a Metal Archives outage cannot stop concert pushes.

## Alternatives considered and rejected
- **Two commands / two containers** (`main.py concerts` and `main.py releases`).
  Rejected: separate state DBs and stack services, and the expensive shared work
  (Spotify pull + hundreds–thousands of throttled Last.fm calls, ADR-0002) would
  run twice for the user who wants both.
- **`NOTIFY_KINDS=concerts,releases`** — one var, list-valued. Rejected: the same
  expressiveness as two booleans but a new parsing/validation surface, and it
  would orphan `CONCERT_CITIES` as the concert on-switch or duplicate it.
- **Muting release pushes but still scanning.** Rejected: it keeps a pointless
  Metal Archives walk every cycle, and the `seen` marks would silently accrue so
  re-enabling releases would show nothing new.
