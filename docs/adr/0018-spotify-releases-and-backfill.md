# ADR-0018: Spotify as a second release source, a backfill, and a few days of lookback

## Status
Accepted (2026-12-22). Amends ADR-0006 (default `MA_LOOKBACK_DAYS`).

## Context
After two days the Match list held 5 Releases, and the Release playlist (ADR-0017) had
one. There were three reasons for this:

- Metal Archives lists metal only. About a third of the taste set is rock (stoner,
  post-rock, alternative), and those bands had no release feed at all.
- Metal Archives was scanned for [today, today + 7] only. Anything that came out before
  matching started, or while the service was down, was never seen.
- Metal Archives adds many Releases after their date. A window starting today never
  sees those.

## Decision
- **Spotify becomes a second source of the release feed.** Each cycle,
  `spotify_releases` checks 100 artists that have a known Spotify id, taking the one
  whose last check (`spotify.checked`) is oldest first. Favorite artists are checked
  at least every 20 hours. A check is two requests: the newest 5 albums and the newest
  5 singles/EPs (`GET /artists/{id}/albums`, still available after February 2026). At
  about 1,800 artists, one full round takes about 4–5 days.
- **Who is checked:** Taste-set artists and Similar artists that have a Spotify id,
  without blocked artists. Untagged artists are left out: "untagged passes" rests on
  Metal Archives listing the band (ADR-0010), and Spotify proves nothing about genre.
  This is the same rule the concert feed follows. For Similar artists, a Spotify id is
  known only once a Discovery match looked them up (ADR-0015), so few are covered.
- **What is announced:**
  - A Release needs a day-exact date within the last 90 days.
  - An artist's first check only lists what it finds. This is the seeding every feed
    does, and it also covers a band that newly joins the Taste set.
  - After the first check, a Release dated within the last 14 days is announced
    through `_announce`, so the `NOTIFY_FILTER` applies. Older ones are listed
    silently. 14 days is longer than one full round.
- **One Release, one entry:** `release_key` = artist key + normalized title without an
  edition suffix (" (Deluxe)", " - Remastered"). A Release that one source already
  recorded is skipped by the other: the Spotify side checks before it records, and the
  Metal Archives side (`drop_duplicates`) marks the other source's copy seen.
- **Releases from Spotify carry the Spotify album URL as their id.** The Release
  playlist takes their tracks directly, with no album search.
- **Backfill:** once (kv `releases_backfilled`), the Metal Archives Releases of the 90
  days before the scan window are matched and recorded silently. MA serves past
  windows; this takes about 75 requests. A failure is retried next cycle.
- **`MA_LOOKBACK_DAYS` defaults to 3 (was 0).** A Release that MA adds shortly after its
  date, or one that came out during a short downtime, is still announced once.

Also in this change:
- Eventim: a day with more than 50 shows across the cities is asked for again city by
  city, so those shows are no longer dropped. The live case was 2027-04-17: 54 shows,
  with the last 4 lost before this change.
- Spotify artist names match with or without a trailing "& The …" ("Uncle Acid" finds
  "Uncle Acid & The Deadbeats"). This applies to Spotify links and album picks only,
  not to matching itself.

## Consequences
- About 200 more Spotify requests per cycle, paced at 0.2 s apart. Spotify does not
  publish its development-mode rate limit.
- Spotify singles count as Releases. A band that puts out three singles ahead of an
  album causes three notifications.
- Releases from Spotify carry no genre text.
- The Spotify feed starts quietly: each band's first check over the first 4–5 days only
  lists. The backfill and the silent listings fill the Match list and the Release
  playlist right away.

## Alternatives considered
- **MusicBrainz release groups per artist:** good coverage and no rate-limit worries,
  but it is 1 request/s and its data lags behind Spotify's. It also gives no album id
  for the playlist.
- **Spotify "New Releases" (browse):** this is a global editorial list, not the user's
  bands.
- **Untagged artists in the Spotify feed:** these are the 1,090 bands the genre gate
  can't place. `python main.py inherit` previews inheriting the genre of their similar
  artists. That is a separate decision.
