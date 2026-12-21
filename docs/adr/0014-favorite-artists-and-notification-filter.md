# ADR-0014: Favorite artists and a Notification filter

## Status
Accepted (2026-12-21).

## Context
The Taste set is broad on purpose (top, playlist and saved-album artists, ADR-0001
and ADR-0010): one song on one playlist is enough. With ~2900 Taste-set artists and
six cities, a single concert scan found 86 Known-artist Concerts and 90 Discovery
Concerts. Every one of them was announced the same way, so the shows of the bands
the user actually listens to drowned among the others.

Discoveries vary just as much. Some are similar to a single Taste-set artist, others
to ten or more. A Discovery similar to many of the user's bands is a much safer bet
than one similar to just one.

## Decision
- **Favorite artists** are the user's Spotify top artists for all three time ranges
  (`short_term`, `medium_term`, `long_term`, 50 each), fetched with the Taste set and
  stored in `kv["favorites"]`. The scope (`user-top-read`) was already granted. On the
  first cycle without the key, they are fetched right away instead of waiting up to
  `TASTE_TTL_HOURS` for the next refresh.
- A **favorite match** is a Known-artist match by a Favorite artist. It is computed
  when the list is read (`rd_fav` in the API), not stored, so a new favorites set
  applies to old matches at once. `GET /api/matches?match=favorite` filters on it.
- A **Strong discovery** is similar to at least `STRONG_SOURCES` = 3 Taste-set
  artists (its `sources`). `min_sources=` on the Match list filters on it.
- **`NOTIFY_FILTER`** (a Setting, default `all`) decides which new matches are
  announced:
  - `all`: every match.
  - `strong`: Known-artist matches plus Strong discoveries.
  - `favorites`: favorite matches only.

  The other matches are still recorded and marked seen, but get no Notification
  (`notified` stays 0). This holds for ntfy and for the Companion app's poll alike,
  since both go through `_announce`.

## Consequences
- The filter changes what is *announced*, never what is *matched*. The Match list,
  the city counts and the Discovery playlist see everything.
- A match left out by the filter is marked seen. Switching the filter back to `all`
  later does not replay it; it stays in the Match list.
- Settings gained a `choice` kind (one of a fixed list of words).
- The threshold of 3 lives in two places: `STRONG_SOURCES` in `main.py` and in the
  app's "Starke Treffer" chip. Change both together.

## Alternatives considered
- **Followed artists on Spotify** as favorites: rarely curated, and deliberately not
  part of the Taste set (CONTEXT.md).
- **Play counts** per artist: Spotify's API offers none; top artists is its own
  ranking of the same thing.
- **Favorites by hand** (an Override mode): possible later. Top artists need no
  upkeep, and they change as the user's listening does.
