# ADR-0015: Spotify links and the Discovery playlist

## Status
Accepted (2026-12-21). The Discovery playlist part is superseded by ADR-0017 (a playlist
of new Releases instead); the Spotify artist links stand.

## Context
A Discovery Concert names a band the user doesn't know yet, and the first question
about it is "what does it sound like?". Up to now the app offered a ticket link and
nothing to listen to.

In February 2026 Spotify changed its Web API for development-mode apps:

- `GET /artists/{id}/top-tracks` was removed, and so was every `popularity` field.
- Search returns at most 10 results.
- Playlists are created with `POST /me/playlists`; their contents are replaced with
  `PUT /playlists/{id}/items`. The `/tracks` routes and
  `POST /users/{id}/playlists` are gone.

## Decision
- **Spotify artist ids.** The Taste set and the Favorite artists bring their ids from
  Spotify itself. For Discovery artists, one track search per artist
  (`artist:"Name"`, 10 results) yields their id, from an artist whose normalized
  name matches. It also yields two of their tracks: the first ones in relevance order
  that the artist leads, one per title. Both are cached in the `spotify` table for 30
  days.
- Lookups run at the end of each cycle (`sync_spotify`), at most 60 per cycle. They
  cover the Similar artist behind every upcoming Discovery Concert and every
  Discovery Release of the last 30 days. Spotify trouble is logged and reported in
  `/api/status` as `spotify_error`; it never fails the cycle.
- The Match list returns `spotify: {artist: id}` per match. The app opens the artist
  on Spotify, and falls back to Spotify's search when no id is known.
- **The Discovery playlist** is a private playlist, "Release Discovery · Entdeckungen
  live". It holds two tracks for each Similar artist with a Discovery Concert in the
  next 90 days, soonest first, at most 100 tracks. It is rewritten only when that
  list changes, and is not created before there is anything to put in it. Hidden
  matches don't count. The playlist can be switched off with `DISCOVERY_PLAYLIST`
  (a Setting, default on).
- **Scopes.** Writing the playlist needs `playlist-modify-private`, which `auth` now
  asks for. spotipy writes the scope it *asked for* into the cached token on every
  refresh, and refuses a cached token that lacks it. The service therefore asks for
  exactly what the cached token was granted (`_oauth` reads it). An older token keeps
  working for everything else. The playlist waits, and `/api/status` reports
  `needs_auth`, until `auth` is run once more.

## Consequences
- The "top tracks" are approximated. On a band with a common name, the id comes from
  the first exact name match in the results, and that can be a namesake.
- spotipy predates the February 2026 routes, so the playlist calls go through its
  generic `_post` and `_put`.
- Deleting the playlist in Spotify only unfollows it. The service keeps updating it
  until `DISCOVERY_PLAYLIST` is off.

## Alternatives considered
- **ListenBrainz or MusicBrainz recordings** for the tracks: no Spotify URIs, and
  matching recordings to Spotify would take a search per track instead of per artist.
- **A playlist of every Discovery match**: too long to be listened to, and mostly
  bands that don't play nearby.
- **Spotify's recommendations or related artists**: removed from development-mode
  apps since late 2024.
