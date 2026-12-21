# ADR-0013: Genre tags from MusicBrainz, similar artists from ListenBrainz

## Status
Accepted (2026-12-21). Replaces the Last.fm source of ADR-0002 (similarity) and
ADR-0010 (genre gate); the rules of both stay as they were.

## Context
On 2026-12-01 Last.fm made every read method of its API Pro-only: `artist.getTopTags`
and `artist.getSimilar` answer HTTP 403 with error 33 ("Pro Required — the owner of
this API key must have an active Pro subscription") unless the key's owner pays.
Only scrobbling stays free.

The service treated that 403 as a transient failure and retried every artist four
times. The first taste build after the switch ran ~13 hours, then ended with all 3104
taste artists untagged and an empty Similar set. Untagged artists never match a
Concert (ADR-0010), so 1943 shows in the concert window produced 0 matches, and
nothing told the user why.

## Decision
Use two open, keyless services from the MetaBrainz Foundation:

- **Genre tags: MusicBrainz** crowd tags (vote counts), read in bulk through
  ListenBrainz's artist metadata endpoint (`/1/metadata/artist/?inc=tag`, 50 artists
  per request). Votes are scaled so the top tag is 100, which keeps the meaning of
  `GENRE_MIN_WEIGHT` and of the whole ADR-0010 rule. Down-voted and zero-vote tags
  are ignored.
- **Similar artists: ListenBrainz** (`labs.api.listenbrainz.org/similar-artists`),
  derived from co-listening sessions. Each list is scaled against its own top hit, so
  1.0 means "the most similar artist there is". `SIMILAR_SCORE_MIN`, the consensus
  rule and `SIMILAR_LIMIT` (ADR-0002) apply unchanged.

Both are keyed by MusicBrainz id (mbid), so every artist is first resolved to one.
The order is cheapest and surest first, because MusicBrainz allows 1 request/s and
sheds its name search in 30–60 s blocks whenever it is busy:

1. an mbid we already hold (Similar artists come with one);
2. the artist's Spotify link on MusicBrainz, 100 Spotify ids per request. This is
   exact and needs no same-name guessing. `fetch_taste` therefore keeps the Spotify id
   of each artist;
3. only then a name search. It takes the hit whose name or alias has the same
   normalized form (ADR-0007), and of several same-named artists the one with the
   most tag votes. A fuzzy near-miss is never accepted.

Caching and failure handling:

- mbid and tags are cached per artist in the `mb` table for `GENRE_TAGS_TTL_DAYS`
  (30). Similar lists are cached per mbid in `lb_similar` for `SIMILAR_TTL_DAYS` (7).
  Each entry's lifetime is stretched by up to +50 % per key, so a cache filled in one
  run does not expire in one go. "Not on MusicBrainz" is cached like any answer;
  failures are never cached. The Last.fm `tags` table is dropped.
- Requests are retried patiently: 1+2+4+8+16+30+30 s, and a Retry-After header is
  honoured. A request that still fails costs only the artists it was for; they count
  as untagged this round.
- 25 failed requests in a row to one source raise `SourceDown`. The taste refresh is
  then abandoned, the cycle carries on with the cached sets, and the error goes out
  once as a notification. It also shows in the app as `last_error` (kept as
  `taste_error` until a refresh succeeds). A dead or changed source is now a visible
  error, not hours of silent retries.
- The User-Agent names the client (`release-discovery/1.0`), as MusicBrainz asks.
  `MUSICBRAINZ_CONTACT` optionally appends a contact (URL or e-mail).
- The source is part of `Cfg.taste_sig`, so the first cycle after deployment rebuilds
  the Taste and Similar sets right away.

## Consequences
- `LASTFM_API_KEY` is gone; the service needs no key besides Spotify's.
- Tag coverage is MusicBrainz's, with fewer votes per artist than Last.fm had. Small
  bands are more often untagged: they still produce Releases, but no Concerts.
  `python main.py genre "Artist"` shows the tags and the verdict; an allow override in
  the app fixes a single artist.
- Similarity comes from listening sessions, not from tags, and leans towards popular
  bands (Metallica sits near the top of most metal lists). Most of those are already
  in the Taste set, and the score floors remove the tail. `python main.py similar
  "Artist"` shows one scaled list.
- The similar-artists endpoint lives on ListenBrainz's "labs" host, and the
  algorithm name is an enum value they may retire. Either failure shows up as
  `SourceDown`, not as an empty result.
- A first build of a ~3k-artist taste takes minutes for the Spotify-linked artists.
  Artists without a Spotify link need one name search each, and while MusicBrainz is
  busy each search can take a minute. After that, nearly everything comes from the
  cache.

## Alternatives considered
- **Last.fm Pro** — no code change, but a recurring payment for a hobby service, on
  terms that changed once already.
- **MusicBrainz name search for every artist** — one request per artist at ≤1/s,
  and the search is the part that is load-shed. Measured: over a minute of 503s in a
  row, which would make a first build last the better part of a day.
- **Deezer related artists** — free and keyless, but Deezer has no artist genres
  (only album genres, and coarse ones). The gate would still need a second source.
- **Spotify** — related artists are gone for new apps (ADR-0002), and artist genres
  are often empty (ADR-0010).
- **Discogs styles** — needs a token, and styles hang off releases, not artists.
