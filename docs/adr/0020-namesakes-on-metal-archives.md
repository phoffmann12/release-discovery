# ADR-0020: Telling namesakes apart on Metal Archives

## Status
Accepted (2026-12-22).

## Context
Releases from Metal Archives are matched to the Taste and Similar sets by band name
only. But Metal Archives has many bands that share a name: four are called Witchcraft.
The 90-day backfill (ADR-0018) made this visible. In the live Match list:
- "Witchcraft – Я исчезаю" is by a Russian gothic metal band, but the user's Witchcraft
  is the Swedish doom band.
- "In Vain – Architects of Mayhem" is by a heavy/thrash band, but the user's In Vain
  plays melodic death metal.

Every Metal Archives row links to its band's page, `/bands/<Name>/<id>`. MusicBrainz
lists that page under "other databases" for most metal artists. Verified: Metallica
links to `/bands/Metallica/125`, and the Witchcraft that MusicBrainz knows links to two
pages, neither of them the Russian band's.

## Decision
- `parse_row` keeps the band page URLs (`band_urls`, in the same order as `bands`), and
  `record_item` stores them with the Release.
- `match` asks `Namesakes(key, band URL)` before accepting a name match from the Taste
  or Similar set. A namesake is rejected only when all of these hold:
  - the artist has an mbid (from the `mb` cache);
  - MusicBrainz links that mbid to one or more Metal Archives band ids;
  - this Release's band id is not among them.

  Everything unknown keeps the old behaviour (match by name): no mbid, no link, no band
  URL, the lookup budget spent, or MusicBrainz down.
- Lookups: `GET /artist/{mbid}?inc=url-rels`, 1/s, cached per mbid in `ma_links` for
  `GENRE_TAGS_TTL_DAYS`. At most 150 per cycle, with 3 attempts each. A run of failures
  stops the lookups for the cycle without failing the scan.
- If a split's first band is a namesake but its second still matches, the split stays.
  It then counts as whatever that second band is, Known-artist or Discovery.
- **Cleanup:** `attach_band_urls` runs once. It rescans the backfill window and adds
  the band URLs to Releases recorded before they were stored. After that, every cycle
  `prune_namesakes` deletes the Metal Archives Releases whose every matching band turned
  out to be a namesake. They stay in the Seen set, so they are never announced.

## Consequences
- Bands that MusicBrainz has no Metal Archives link for are still matched by name.
  That includes most untagged artists (Glyph, Chants, Inherited), which are often
  little known, and so are their namesakes.
- The first cycles after the deploy spend up to about 2.5 minutes on MusicBrainz
  lookups. After that, only newly matched artists need a lookup.
- The Spotify half of the release feed (ADR-0018) is unaffected: it goes by Spotify
  artist id, not name. Concerts (Eventim) are still matched by name. Eventim has no
  comparable link.

## Alternatives considered
- **The reverse lookup** (Metal Archives URL → MusicBrainz artist, 100 per request): it
  needs MusicBrainz's exact spelling of the URL, and it says nothing for the many
  obscure namesakes that aren't on MusicBrainz at all. The per-artist lookup also
  catches those.
- **Comparing genres** (Metal Archives' genre against the MusicBrainz tags): fuzzy, and
  wrong whenever a band's style changed.
