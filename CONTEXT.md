# CONTEXT

Domain glossary for the metal-release notifier. These are the words we use in
code, ADRs, and notifications. Don't drift to synonyms.

## Glossary

- **Release** — a new or upcoming album/EP/etc. listed on Metal Archives, or a
  new album/single/EP on Spotify, that is a candidate for a notification. All
  release types count (full-length, EP, single, demo, split, live, compilation,
  reissue). One Release is one band + title, whichever source has it (ADR-0018).
- **Taste set** — the artists derived from the user's Spotify that define "my
  taste": the union of **top artists**, **playlist artists**, and **saved-album
  artists** (deliberately *not* followed artists), **minus everything the Genre
  gate drops**. What Spotify returns is broad and noisy; the gate is what makes it
  a rock/metal set.
- **Genre gate** — the rule that only rock/metal artists may match (ADR-0010):
  judged from MusicBrainz tags (ADR-0013), an artist passes iff its strongest allowed tag is
  a real one and no blocked genre outweighs it. Applied to the Taste set and the
  Similar set alike.
- **Untagged artist** — one MusicBrainz has no tags for (or doesn't know). Passes the Genre gate for the
  release feed only (a Metal Archives hit proves the genre); never matches a
  Concert.
- **Similar artist** — an artist related to a Taste-set artist, from **ListenBrainz**
  co-listening data, scored 0–1 against each list's top hit. See ADR-0002, ADR-0013. Must pass the
  Genre gate itself — a rock band's neighbours are not all rock.
- **Known-artist match** — a Release whose band is in the Taste set. Serves the
  "never miss a drop" goal. Fires for *all* release types. Matched by name, except
  that a **namesake** — another Metal Archives band of the same name, told apart by
  the Metal Archives page MusicBrainz links the artist to — never matches (ADR-0020).
- **Discovery match** — a Release whose band is a **high-confidence** Similar
  artist not itself in the Taste set: match score ≥0.6 to any one taste artist, or
  similar to ≥2 taste artists (consensus) *and* a best match ≥0.3 (the consensus
  score floor, ADR-0002 — keeps list-tail co-occurrence from flooding discovery).
  Serves the "find me new bands" goal without flooding.
- **Notification** — the announcement of a matched Release or Concert, tagged
  known-artist or discovery: an ntfy push (ADR-0005), a notification posted by the
  Companion app when it polls (ADR-0012), or both. An item counts as announced once
  the service has handed it to its channel(s). From 4 in one scan (or one poll), a
  single message lists them all (ADR-0019).
- **Concert** — an upcoming live event from **Eventim** (ADR-0008) within the
  user's cities and date window, a candidate for a notification. Matched the same
  way as a Release: its performers (Eventim `attractions`) are checked against the
  Taste set (known-artist Concert) and the high-confidence Similar set (discovery
  Concert). Opt-in via `CONCERT_CITIES`; "near me" is a **list of cities**, because
  Eventim's geo filter is city-based, not a radius (ADR-0008).
- **Feed** — one of the two independently switchable sources of Notifications:
  the **release feed** (Metal Archives plus the artists' Spotify releases,
  ADR-0018; on by default, off with `RELEASES_ENABLED=false`) and the **concert
  feed** (Eventim, off by default, on with `CONCERT_CITIES`). Both match against the same Taste and Similar sets, so
  the taste refresh runs whenever either feed is on (ADR-0009).
- **Override** — a manual per-artist decision that beats the Genre gate (ADR-0011):
  **allow** (always passes, and is followed even if Spotify doesn't know the artist)
  or **block** (never matches anything, and the matches it takes away leave the
  Match list until the block is lifted, ADR-0016).
- **Setting** — a configuration value the companion app may change at runtime; the
  env var is its default, a saved Setting overrides it (ADR-0011).
- **Match list** — every matched Release and Concert the service has recorded, with
  whether a Notification went out. What the companion app shows; not a Feed.
- **Companion app** — the Android app in `android/`: shows the Match list and the
  Genre gate's verdict per artist, edits Settings and Overrides. All logic stays in
  the notifier.
- **Favorite artist** — one of the user's **Spotify top artists** (short, medium and
  long term, up to 50 each), refreshed with the Taste set (ADR-0014). What they
  actually listen to, as opposed to every band on a playlist. A Known-artist match
  by a Favorite artist is a **favorite match**.
- **Strong discovery** — a Discovery match whose Similar artist is similar to at
  least 3 Taste-set artists (ADR-0014). The app's "Starke Treffer" chip and the
  `strong` Notification filter use it.
- **Notification filter** — which new matches are announced (`NOTIFY_FILTER`,
  ADR-0014): `all`, `strong` (Known-artist matches plus Strong discoveries) or
  `favorites` (favorite matches only). The rest still lands in the Match list.
- **Release playlist** — a private Spotify playlist the service keeps in step with
  the Releases of the Match list that came out in the last 90 days: two tracks off
  each one's album (ADR-0017, replacing ADR-0015's concert-based Discovery playlist).
  Needs the `playlist-modify-private` scope, i.e. one re-run of `auth`.
- **Hidden match** — a Match-list entry the user swiped away in the app. Still
  recorded and deduped; left out of the list, the city counts and the Release
  playlist.
- **Seen set** — Releases and Concerts already notified, so we never notify the
  same one twice. A Concert's identity is the show (date + city + headliner), not
  the ticket product, since Eventim lists one show under several product ids.
