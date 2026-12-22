# ADR-0019: Friday priority, bundled notifications, concerts sorted by date

## Status
Accepted (2026-12-22). Builds on ADR-0018. Carries out the "ponytail" note of ADR-0006.

## Context
The Spotify release source (ADR-0018) works through the artists in a fixed rotation:
about 4–5 days per round, with Favorite artists checked at least every 20 hours. But
nearly all Spotify releases come out on Friday at midnight. In the plain rotation, a
Friday release by a band that isn't a favorite is found anywhere from hours to days
later. When it is found does not depend on how likely that band was to release
something.

Fridays also produce bursts. One scan can find a handful of Releases, singles
included, and each became its own ntfy push and its own Android notification.

Separately, the user wants the concert list sorted by date by default: a concert is
about when it happens, not when it was found.

## Decision
- **Friday priority (UTC weekday):** artists not yet checked that day go first —
  Favorite artists, then *active* artists, newest release first. Active means a release
  within the last 365 days, taken from `spotify.latest`, which every check updates.
  After them comes the usual order. The per-cycle budget stays at 100 artists, so over
  4 cycles a Friday covers the favorites plus roughly the 300 most recently active
  bands.
- **Bundling:** `_announce` takes all the new matches of one scan. NOTIFY_FILTER is
  applied first. If 4 or more remain, they go out as one ntfy message ("6 new
  releases", one line per match, at most 12 lines). Below 4, each still gets its own
  message as before. The app's poll does the same: from 4 new matches in one poll on,
  it posts one notification ("6 neue Releases", InboxStyle). Either way, each item is
  still recorded as notified.
- **Concerts sort by date:** in the app, switching the kind chip to *Konzerte* turns on
  *Nach Datum*. Switching away from concerts turns it off, along with a time window
  (`MatchFilter.withKind`). The user can still switch it off by hand while on
  concerts. A filter saved before this change stays as it was saved.

## Consequences
- A bundled ntfy message has no click URL. Tapping it opens nothing in particular; the
  app or the Match list has the details.
- A scan rarely mixes Releases and Concerts, since they are separate scans. In the app,
  a poll can mix them, and the title then names both.
- The Friday check uses UTC. Spotify publishes at midnight local time (23:00 UTC in
  winter), and the first Friday cycle at most 6 hours later catches it.

## Alternatives considered
- **More checks on Fridays:** this would cover more bands, but Spotify's
  development-mode rate limit is undisclosed. It can be revisited once live logs
  show no throttling.
- **A daily digest instead of per-scan bundling:** this would delay single important
  matches, which ADR-0006 rejected.
