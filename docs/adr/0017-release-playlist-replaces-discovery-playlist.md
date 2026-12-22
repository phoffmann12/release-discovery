# ADR-0017: A Release playlist replaces the Discovery playlist

## Status
Accepted (2026-12-22). Supersedes the Discovery playlist of ADR-0015; the Spotify
artist links stay as they are.

## Context
The Discovery playlist (ADR-0015) held two tracks of every Similar artist with a
Discovery Concert in the next 90 days. After one day of use, the user asked for a
playlist of new Releases instead: hearing what the bands put out matters more to
them than previewing who plays nearby.

## Decision
- The **Release playlist** holds two tracks off every Release of the Match list that
  came out in the last 90 days (date between today − 90 days and today). Both
  Known-artist and Discovery matches count. Newest Release first, at most 100 tracks.
  Hidden matches and matches taken away by a Block override (ADR-0016) are left out.
- **Finding a Release on Spotify:** an album search, `album:"Title" artist:"Band"`
  (10 results). The album must be by the band, with the same normalized title or the
  title plus an edition suffix ("… (Deluxe)"); an exact title wins. Its tracks come
  from Get Album Tracks, in running order. Tracks under 90 s (intros, interludes) are
  skipped when the album has enough full-length tracks. Both endpoints remain in the
  February 2026 API.
- **Caching:** the result is stored per Release in `spotify_albums`. A Release not
  found ("[]") is searched again after 48 hours, because Metal Archives lists Releases
  before they come out, and a smaller Release may reach Spotify late or never. At most
  30 album searches per cycle.
- The existing playlist is reused. On its first update it is renamed to "Release
  Discovery · Neue Releases" with a new description (Change Playlist Details), so the
  user doesn't end up with two playlists.
- The Setting is renamed to `release_playlist` (`RELEASE_PLAYLIST`, default on). A
  value saved for the old `discovery_playlist` key is ignored like any unknown key.

## Consequences
- Releases enter the Match list only from the day matching started, and Metal Archives
  is scanned for the coming week only (`NOTIFY_LEAD_DAYS`). The playlist therefore
  starts small and fills up over weeks.
- Underground Releases (demos, tape-only EPs) often never reach Spotify and stay out
  of the playlist.
- A split has several bands; only the first one is used in the album search.
- `/api/status` reports `playlist.releases` instead of `playlist.artists`.

## Alternatives considered
- **Both playlists:** two playlists to keep in step for one user who asked for one.
- **Each band's popular songs instead of the new album's:** they would say nothing
  about the new Release, and Spotify no longer offers top tracks anyway (ADR-0015).
- **The whole album:** a single LP would fill the playlist.
