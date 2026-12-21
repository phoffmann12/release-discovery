# ADR-0010: Only rock/metal artists may match — genre gate from Last.fm tags

## Status
Accepted (2026-12-19). Source replaced by ADR-0013 (2026-12-21): the tags are now
MusicBrainz's, read through ListenBrainz. The rule itself is unchanged.

## Context
The Taste set is deliberately broad: every artist in the user's Spotify top lists,
playlists and saved albums. That was harmless while Metal Archives was the only feed —
"an artist with no Metal Archives entry can't produce a match" did the genre filtering
for free. The concert feed (ADR-0008) broke that assumption: Eventim lists everything,
so pop, hip-hop and schlager acts from party playlists matched as known-artist Concerts,
and their Similar artists matched as discovery Concerts. On the release side the same
unfiltered set caused name-collision matches (a pop artist sharing a name with an
unrelated Metal Archives band).

## Decision
Every artist — Taste set and Similar set alike — must pass a **genre gate** before it
may match anything. The gate reads Last.fm `artist.getTopTags` (weights 0–100, top
tag = 100) and classifies each tag by substring keyword: look-alike (ignored), allow,
block, or neutral, in that order. An artist is rock/metal iff

- its strongest allowed tag weighs ≥ `GENRE_MIN_WEIGHT` (30), **and**
- no blocked tag outweighs it.

The second condition is the point: "has a rock tag somewhere" lets in every pop act
tagged `pop rock`; "rock/metal is its dominant genre" does not.

- The gate runs at taste-refresh time. Dropped Taste artists are not used as seeds
  for Similar either, which also saves their `getSimilar` calls.
- Tags are cached in the state DB for `GENRE_TAGS_TTL_DAYS` (30); the first refresh
  after enabling costs one extra throttled call per artist, later ones almost none.
- **Untagged artists** (Last.fm knows no tags, or not the artist) pass for the release
  feed only: a Metal Archives hit is itself the genre proof, and underground bands are
  exactly the ones Last.fm has no tags for. The concert feed has no such proof and
  matches tagged artists only.
- Changing any gate setting invalidates the cached Taste/Similar sets immediately.
- `GENRE_FILTER=false` restores the old ungated behaviour.

## Consequences
- A band the user loves that is not rock/metal (synthwave, hip-hop, …) no longer
  produces Concert notifications. That is the requested behaviour; widen `GENRE_ALLOW`
  to bring a genre back.
- Genre quality is Last.fm's crowd tagging. `python main.py genre "Artist"` shows the
  tags and the verdict for tuning.
- Bare `hardcore` is not an allow keyword (it is gabber as often as punk); hardcore
  punk bands pass through `punk`, `hardcore punk`, `post-hardcore`, `metalcore`.
- One more name-keyed lookup against Last.fm; a same-named artist there can borrow
  another's tags.

## Alternatives considered
- **Spotify artist genres** — no extra calls, but the field is frequently empty and
  Spotify has been removing data from development-mode apps (ADR-0002).
- **Eventim's own categories** — only the top-level category filter works (ADR-0008),
  and it lumps "Rock & Pop" together.
- **Require a Metal Archives entry for concerts too** — would drop all non-metal rock,
  and doubles the load on the one ban-prone source (ADR-0003).
