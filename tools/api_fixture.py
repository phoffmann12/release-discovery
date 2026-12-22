#!/usr/bin/env python3
"""Serve the companion API with canned data — no Spotify, MusicBrainz,
ListenBrainz, Metal Archives or Eventim.

For developing the Android app and for its ApiTest:

    python tools/api_fixture.py [port]        # token: sekrit
    RD_TEST_URL=http://127.0.0.1:8787 gradle test      (in android/)

The data goes through the real pipeline (genre gate, matching, match list), only the network
sources are stubbed, so the API answers exactly as the service would.
"""
import datetime, os, sys, tempfile, time

os.environ.update(STATE_DB=os.path.join(tempfile.mkdtemp(), "state.db"), NTFY_TOPIC="fixture", CONCERT_CITIES="Köln", API_TOKEN="sekrit")
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import main as m, api

TAGS = {
    "Metallica": [("thrash metal", 100), ("metal", 90), ("heavy metal", 70)],
    "Ghost": [("heavy metal", 100), ("doom metal", 60), ("rock", 55)],
    "Taylor Swift": [("pop", 100), ("country", 60), ("pop rock", 40)],
    "Dua Lipa": [("pop", 100), ("dance", 70)],
    "Obscure Kvlt": [],
    "Slayer": [("thrash metal", 100), ("metal", 80)], "Megadeth": [("thrash metal", 100), ("heavy metal", 75)],
    "Tribulation": [("gothic metal", 100), ("death metal", 70)], "Lady Gaga": [("pop", 100), ("dance", 80)],
    "Nameless": [],
}
SIMILAR = {"Metallica": [("Megadeth", 0.95), ("Slayer", 0.9), ("Nameless", 0.9)],
           "Ghost": [("Tribulation", 0.8), ("Lady Gaga", 0.7)]}
m.mb_search = lambda name: ("mbid:" + name) if name in TAGS else ""
m.mb_by_spotify = lambda sids: {}
m.lb_tags = lambda ids: {i: TAGS.get(i[5:], []) for i in ids}
m.lb_similar = lambda mbid: [(n, "mbid:" + n, s) for n, s in SIMILAR.get(mbid[5:], [])]
m.fetch_taste = lambda sp: {n: "" for n in ["Metallica", "Ghost", "Taylor Swift", "Dua Lipa", "Obscure Kvlt"]}
m.fetch_favorites = lambda sp: {"Ghost": "sp-ghost"}   # the Favorite artist (ADR-0014)
m._spotify = lambda: None
# ADR-0015: a track search finds every Discovery artist; the token may write playlists
m.spotify_lookup = lambda sp, name, known="": (known or "sp-" + m.normalize(name),
                                               [f"spotify:track:{m.normalize(name)}-{i}" for i in (1, 2)])
m.token_scopes = lambda: {m.PLAYLIST_SCOPE}
PLAYLIST = []
m.playlist_write = lambda sp, pid, uris, rename=False: PLAYLIST.append(uris) or "pl1"
# ADR-0017: every Release is on Spotify, two tracks each
m.release_album = lambda sp, band, title, album_id="": (album_id or "alb-" + m.normalize(title),
                                                         [f"spotify:track:{m.normalize(title)}-{i}" for i in (1, 2)])
# ADR-0018: on Spotify, Ghost (the one taste artist with a Spotify id) put out a single
# three days ago; the first check lists it without announcing it
m.artist_releases = lambda sp, aid: [{
    "id": "ghost-lachryma", "name": "Lachryma", "album_type": "single", "total_tracks": 2,
    "release_date": (datetime.date.today() - datetime.timedelta(days=3)).isoformat(),
    "release_date_precision": "day", "artists": [{"name": "Ghost"}]}] if aid == "sp-ghost" else []
m.notify = lambda *a, **k: True
real_sleep, m.time.sleep = time.sleep, lambda s: None


def show(i, date, venue, *acts, city="Köln"):
    return {"id": f"eventim:{i}", "acts": list(acts), "title": acts[0], "city": city, "venue": venue,
            "date": date, "start": f"{date}T20:00:00+01:00" if i == 1 else "", "url": "https://www.eventim.de/"}


def release(i, band, album, kind, genre, date):
    return {"band": band, "bands": [band], "album": album, "type": kind, "genre": genre, "date": date,
            "url": f"https://www.metal-archives.com/albums/x/y/{i}"}


shows = [show(1, "2099-01-01", "RheinEnergieSTADION", "Metallica")]
releases = [release(1, "Metallica", "Reload II", "Full-length", "Thrash Metal", "January 5th, 2099")]
m.scan_concerts = lambda: shows
m.scan_releases = lambda frm=None, to=None: releases if frm is None else []   # no backfill
con = m.db()
m.cycle(con)   # first cycle seeds silently; what follows counts as new and "notified"
shows += [show(2, "2099-02-10", "Palladium", "Slayer"),
          show(3, "2099-03-05", "Lanxess Arena", "Ghost", "Tribulation"),
          show(4, "2099-04-20", "Westfalenhalle", "Megadeth", city="Dortmund"),
          show(5, "2099-05-01", "Lanxess Arena", "Taylor Swift"), show(6, "2099-05-02", "Carlswerk", "Nameless"),
          # soon: inside the app's 30-day window whatever day the fixture runs
          show(7, (datetime.date.today() + datetime.timedelta(days=10)).isoformat(), "Gloria", "Megadeth")]
releases += [release(2, "Ghost", "Skeletá Live", "Live album", "Heavy/Doom Metal", "February 14th, 2099"),
             release(3, "Tribulation", "Hamartia II", "EP", "Gothic Metal", "March 1st, 2099"),
             release(4, "Obscure Kvlt", "Demo MMXCIX", "Demo", "Raw Black Metal", "January 20th, 2099"),
             # out five days ago: the only one old enough for the Release playlist
             release(5, "Metallica", "Lux Aeterna", "Single", "Heavy Metal",
                     (lambda d: f"{d:%B} {d.day}, {d.year}")(datetime.date.today() - datetime.timedelta(days=5)))]
m.cycle(con)


def announce_one(*_):
    """SIGUSR1: a new show turns up and gets announced — to try the app's notifications."""
    shows.append(show(len(shows) + 1, "2099-06-06", "Turbinenhalle", "Megadeth", "Slayer"))
    m.cycle(m.db())


if __name__ == "__main__":
    import signal
    signal.signal(signal.SIGUSR1, announce_one)
    srv = api.start(m, port=int(sys.argv[1]) if len(sys.argv) > 1 else 8787)
    print(f"fixture API on http://0.0.0.0:{srv.server_address[1]}  token: sekrit", flush=True)
    while True:
        real_sleep(3600)
