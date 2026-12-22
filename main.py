#!/usr/bin/env python3
"""Metal-release notifier. See CONTEXT.md + docs/adr/ for the design.

Pipeline: Spotify taste -> genre gate (MusicBrainz tags: rock/metal only, ADR-0010,
ADR-0013) -> ListenBrainz similar (high-confidence, gated too) -> scan Metal Archives ->
normalized-name match -> ntfy push, one per new release. The same
taste/similar sets also drive an opt-in concert scan of Eventim (ADR-0008). Either
feed can be switched off on its own: RELEASES_ENABLED / CONCERT_CITIES (ADR-0009).

Commands:
  python main.py run       # loop forever (default; container entrypoint); serves the
                           # companion-app API too when API_TOKEN is set (ADR-0011)
  python main.py once      # one scan cycle, then exit
  python main.py auth      # one-time interactive Spotify login
  python main.py selftest  # run the built-in asserts
  python main.py genre "Band" ["Band 2" ...]   # MusicBrainz tags + genre-gate verdict
  python main.py similar "Band"                # ListenBrainz similar artists, scaled
"""
import os, sys, re, json, html, time, zlib, sqlite3, threading, unicodedata, datetime, collections
import requests
from curl_cffi import requests as cffi_requests
import spotipy
from spotipy.oauth2 import SpotifyOAuth, SpotifyOauthError
from spotipy.cache_handler import CacheFileHandler

SCOPES = "user-top-read user-library-read playlist-read-private playlist-read-collaborative"
# ADR-0015/0017: the Release playlist writes to a private playlist. `auth` asks for it; a
# token granted before that keeps working for everything else and the playlist waits.
PLAYLIST_SCOPE = "playlist-modify-private"


def _env_bool(v):
    return str(v).strip().lower() not in ("", "0", "false", "no", "off")


# ADR-0010 genre gate defaults. All three lists are lowercase SUBSTRING keywords matched
# against MusicBrainz tag names. A tag is classified in this order: look-alike -> ignored,
# allow -> counts for the artist, block -> counts against, anything else -> neutral.
GENRE_ALLOW = ("rock,metal,punk,grunge,post-hardcore,melodic hardcore,deathcore,grindcore,"
               "doom,sludge,stoner,thrash,djent,screamo,crust,nwobhm,visual kei,"
               "neue deutsche härte,neue deutsche harte")
# Tags that merely CONTAIN an allow keyword but are a different genre. Bare "hardcore" is
# deliberately not an allow keyword at all: in crowd tagging it is as much gabber as it is punk.
GENRE_LOOKALIKE = "cyberpunk,steampunk,daft punk,rocksteady,lovers rock,punk rap"
GENRE_BLOCK = ("pop,hip-hop,hip hop,hiphop,rap,rnb,r&b,soul,funk,electro,dance,house,techno,"
               "trance,edm,dubstep,drum and bass,hardstyle,gabber,schlager,country,reggae,"
               "jazz,classical,soundtrack,singer-songwriter,folk,latin,disco,comedy")


def _env_list(v):
    return [x.strip().lower() for x in v.split(",") if x.strip()]


# ADR-0014: which new matches are announced. all: every one; strong: Known-artist matches plus
# Strong discoveries; favorites: Favorite artists only. The rest is listed silently.
NOTIFY_FILTERS = ("all", "strong", "favorites")
# A Strong discovery is similar to at least this many Taste-set artists (the app's chip too).
STRONG_SOURCES = 3


# ADR-0011: the settings the companion app may change at runtime. Env vars give the
# defaults; a value saved through the API is stored in the state DB and overrides it.
# kind: bool | int/float (with bounds) | words (lowercase keyword list) | names (list, case kept)
#       | choice (one of the listed words)
SETTINGS = {
    "releases_enabled": ("bool",),
    "lead_days": ("int", 0, 60),
    "concert_cities": ("names",),
    "concert_lookahead": ("int", 1, 730),
    "genre_filter": ("bool",),
    "genre_allow": ("words",),
    "genre_block": ("words",),
    "genre_lookalike": ("words",),
    "genre_min_weight": ("int", 0, 100),
    "score_min": ("float", 0, 1),
    "consensus": ("int", 1, 50),
    "consensus_score_min": ("float", 0, 1),
    "notify_filter": ("choice",) + NOTIFY_FILTERS,
    "release_playlist": ("bool",),
}


def coerce_setting(key, value):
    """Validate one setting from the API; raises ValueError with a message fit to show."""
    spec = SETTINGS.get(key)
    if not spec:
        raise ValueError(f"unknown setting: {key}")
    kind = spec[0]
    if kind == "bool":
        if not isinstance(value, bool):
            raise ValueError(f"{key}: expected true or false")
        return value
    if kind == "choice":
        if value not in spec[1:]:
            raise ValueError(f"{key}: expected one of {', '.join(spec[1:])}")
        return value
    if kind in ("words", "names"):
        if not isinstance(value, list) or not all(isinstance(x, str) for x in value):
            raise ValueError(f"{key}: expected a list of strings")
        out = [x.strip().lower() if kind == "words" else x.strip() for x in value]
        out = list(dict.fromkeys(x for x in out if x))
        if key == "genre_allow" and not out:
            raise ValueError("genre_allow must not be empty — switch genre_filter off instead")
        return out
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise ValueError(f"{key}: expected a number")
    if kind == "int" and value != int(value):
        raise ValueError(f"{key}: expected a whole number")
    v = int(value) if kind == "int" else float(value)
    if not spec[1] <= v <= spec[2]:
        raise ValueError(f"{key}: must be between {spec[1]} and {spec[2]}")
    return v

class Cfg:
    def __init__(self):
        e = os.environ.get
        self.spotify_id = e("SPOTIFY_CLIENT_ID", "")
        self.spotify_secret = e("SPOTIFY_CLIENT_SECRET", "")
        self.spotify_redirect = e("SPOTIFY_REDIRECT_URI", "http://127.0.0.1:8888/callback")
        self.spotify_cache = e("SPOTIFY_CACHE", "/data/.spotify-token")
        # ADR-0013: MusicBrainz asks clients to name themselves with a contact (a URL or
        # e-mail) in the User-Agent and throttles anonymous ones harder. Optional.
        self.mb_contact = e("MUSICBRAINZ_CONTACT", "").strip()
        self.ntfy_url = e("NTFY_URL", "https://ntfy.sh").rstrip("/")
        self.ntfy_topic = e("NTFY_TOPIC", "")
        self.db = e("STATE_DB", "/data/state.db")
        self.scan_interval = float(e("SCAN_INTERVAL_HOURS", "6"))
        self.ttl = float(e("TASTE_TTL_HOURS", "24"))
        self.lookback = int(e("MA_LOOKBACK_DAYS", "3"))
        self.lead_days = int(e("NOTIFY_LEAD_DAYS", "7"))
        self.score_min = float(e("SIMILAR_SCORE_MIN", "0.6"))
        self.consensus = int(e("SIMILAR_CONSENSUS", "2"))
        # Consensus alone (co-occurring in >=N similar-lists) let list-tail noise qualify:
        # with a 2.4k-artist taste set, bands appearing at score ~0.05 in two lists inflated
        # discovery to ~5x the taste set (ADR-0002). Require the consensus path to also clear
        # this modest score floor. Set to 0 to restore the old score-free consensus (legacy OR).
        self.consensus_score_min = float(e("SIMILAR_CONSENSUS_SCORE_MIN", "0.3"))
        self.similar_limit = int(e("SIMILAR_LIMIT", "50"))
        self.similar_ttl_days = float(e("SIMILAR_TTL_DAYS", "") or 7)
        # ADR-0010: genre gate. `e(...) or default` on purpose — a compose file passing an
        # unset variable through as "" must mean "default", not "empty list".
        self.genre_filter = _env_bool(e("GENRE_FILTER", "") or "true")
        self.genre_allow = _env_list(e("GENRE_ALLOW", "") or GENRE_ALLOW)
        self.genre_lookalike = _env_list(e("GENRE_LOOKALIKE", "") or GENRE_LOOKALIKE)
        self.genre_block = _env_list(e("GENRE_BLOCK", "") or GENRE_BLOCK)
        self.genre_min_weight = int(e("GENRE_MIN_WEIGHT", "") or 30)
        self.genre_tags_ttl_days = float(e("GENRE_TAGS_TTL_DAYS", "") or 30)
        # ADR-0009: releases are on by default; set false to run concerts-only. The taste
        # refresh still runs either way — concert matching needs the same taste/similar sets.
        self.releases_enabled = _env_bool(e("RELEASES_ENABLED", "true"))
        # Concerts (ADR-0008, opt-in). Eventim's geo filter is city-based, not a radius,
        # so "near me" is a list of cities. Empty CONCERT_CITIES disables the feature.
        # ADR-0014/0015. An unknown NOTIFY_FILTER falls back to "all" rather than going quiet.
        self.notify_filter = (e("NOTIFY_FILTER", "") or "all").strip().lower()
        if self.notify_filter not in NOTIFY_FILTERS:
            self.notify_filter = "all"
        self.release_playlist = _env_bool(e("RELEASE_PLAYLIST", "") or "true")
        self.concert_cities = [c.strip() for c in e("CONCERT_CITIES", "").split(",") if c.strip()]
        self.concert_lookahead = int(e("CONCERT_LOOKAHEAD_DAYS", "180"))
        self.concert_max_pages = int(e("CONCERT_MAX_PAGES", "120"))
        self.eventim_webid = e("EVENTIM_WEB_ID", "web__eventim-de")
        self.eventim_lang = e("EVENTIM_LANGUAGE", "de")
        self.eventim_category = e("EVENTIM_CATEGORY", "Konzerte")
        self.user_agent = e("USER_AGENT", "Mozilla/5.0 (X11; Linux x86_64) "
                            "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36")
        # ADR-0011: companion-app API. Off unless a token is set — it can change settings,
        # so it never runs unauthenticated.
        self.api_token = e("API_TOKEN", "")
        self.api_port = int(e("API_PORT", "") or 8787)
        self._defaults = {k: getattr(self, k) for k in SETTINGS}

    def apply(self, stored):
        """Effective config = env defaults + whatever the app saved. A stored value that
        no longer validates falls back to its default rather than breaking the cycle."""
        for k, v in self._defaults.items():
            setattr(self, k, list(v) if isinstance(v, list) else v)
        for k, v in (stored or {}).items():
            try:
                setattr(self, k, coerce_setting(k, v))
            except ValueError:
                pass

    @property
    def taste_sig(self):
        # Everything the cached taste/similar sets depend on; a change forces a refresh.
        return json.dumps([self.genre_filter, self.genre_allow, self.genre_lookalike,
                           self.genre_block, self.genre_min_weight, self.score_min,
                           self.consensus, self.consensus_score_min,
                           "brainz"])  # ADR-0013: the source; changing it rebuilds the sets


CFG = Cfg()
# ADR-0013: MusicBrainz + ListenBrainz. An honest client name, not the browser UA: both
# are open APIs that ask to be told who is calling.
BRAINZ = requests.Session()
BRAINZ.headers.update({"Accept": "application/json", "User-Agent": "release-discovery/1.0"
                       + (f" ( {CFG.mb_contact} )" if CFG.mb_contact else "")})
# ADR-0003: Metal Archives is Cloudflare-fronted and 403s plain requests even
# with a browser UA (verified). curl_cffi impersonates Chrome's TLS fingerprint.
MA_SESSION = cffi_requests.Session(impersonate="chrome")
# ADR-0008: Eventim's public search API is what eventim.de's frontend calls; a plain
# requests UA risks blocking, so ride the same Chrome TLS impersonation as MA. Separate
# session to keep cookies/throttle independent of the MA scrape.
EVENTIM_SESSION = cffi_requests.Session(impersonate="chrome")


LOG = collections.deque(maxlen=300)  # tail for /api/log — the app's window into the container


def log(msg):
    line = f"[{now_iso()}] {msg}"
    LOG.append(line)
    print(line, flush=True)


def now_iso():
    return datetime.datetime.now(datetime.timezone.utc).isoformat()


# ---------------------------------------------------------------- normalize
def normalize(name):
    """ADR-0007: lowercase, strip diacritics + non-alphanumerics, drop leading 'the'."""
    s = unicodedata.normalize("NFKD", name or "")
    s = "".join(c for c in s if not unicodedata.combining(c))
    s = s.lower()
    s = re.sub(r"^the\s+", "", s)
    return re.sub(r"[^a-z0-9]+", "", s)


def norm_set(names):
    # Drop empties: names in non-Latin scripts (Аркона, 陰陽座) normalize to "" and
    # would otherwise match every non-Latin band. (review #2)
    return {n for n in (normalize(x) for x in names) if n}


# ------------------------------------------------------------------ spotify
def token_scopes():
    """What the cached Spotify token was granted (empty when there is none)."""
    tok = CacheFileHandler(cache_path=CFG.spotify_cache).get_cached_token() or {}
    return set((tok.get("scope") or "").split())


def _oauth(scope=None):
    # spotipy stores the scope it *asked for* in the cached token on every refresh, and
    # rejects a token whose scope lacks it. So ask for exactly what the cached token was
    # granted: asking for more would lock out an older token, asking for less would make
    # the next refresh forget the playlist scope.
    if scope is None:
        scope = SCOPES + (" " + PLAYLIST_SCOPE if PLAYLIST_SCOPE in token_scopes() else "")
    return SpotifyOAuth(
        client_id=CFG.spotify_id, client_secret=CFG.spotify_secret,
        redirect_uri=CFG.spotify_redirect, scope=scope,
        cache_handler=CacheFileHandler(cache_path=CFG.spotify_cache),
        open_browser=False,
    )


def cmd_auth():
    oauth = _oauth(SCOPES + " " + PLAYLIST_SCOPE)
    print("1) Open this URL, log in, and approve:\n")
    print("   " + oauth.get_authorize_url() + "\n")
    print("2) Your browser redirects to a page that won't load. Copy its FULL")
    print("   address-bar URL and paste it below.\n")
    redirect = input("Pasted redirect URL: ").strip()
    oauth.get_access_token(oauth.parse_response_code(redirect), as_dict=False)
    print(f"\nToken cached at {CFG.spotify_cache}. You can start the service now.")


def _spotify():
    # A headless service must never fall into spotipy's interactive prompt: with no
    # cached token, SpotifyOAuth(open_browser=False) prints the auth URL and blocks on
    # input(), which EOFErrors in a detached container. Pre-validate the cached token
    # (validate_token refreshes it in-place if it's merely expired) and raise
    # SpotifyOauthError when nothing usable is cached, so refresh_taste_if_stale nags
    # for re-auth and rides on cached taste instead of crash-looping.
    oauth = _oauth()
    if not oauth.validate_token(oauth.cache_handler.get_cached_token()):
        raise SpotifyOauthError("no cached Spotify token — run `python main.py auth`")
    # requests_timeout: spotipy defaults to no timeout, so a stalled socket would hang
    # the whole cycle forever. Bound it like every other HTTP call in this module.
    return spotipy.Spotify(auth_manager=oauth, requests_timeout=30)


def fetch_taste(sp):
    """Taste set = top ∪ playlist ∪ saved-album artists (CONTEXT.md), as {name: spotify
    id}. The id ("" for local files) is how MusicBrainz finds the artist (ADR-0013)."""
    names = {}

    def add(artists):
        for a in artists or []:
            if a and a.get("name"):
                if not names.get(a["name"]):
                    names[a["name"]] = a.get("id") or ""

    for tr in ("medium_term", "long_term"):
        add(sp.current_user_top_artists(limit=50, time_range=tr)["items"])
    res = sp.current_user_saved_albums(limit=50)
    while res:
        for it in res["items"]:
            add(it["album"]["artists"])
        res = sp.next(res) if res.get("next") else None
    pls = sp.current_user_playlists(limit=50)
    while pls:
        for pl in pls["items"]:
            if not pl:  # Spotify occasionally returns null playlist entries (review #11)
                continue
            items = sp.playlist_items(pl["id"], limit=100,
                                      fields="items(track(artists(name,id))),next")
            while items:
                for it in items["items"]:
                    tr = it.get("track") if it else None
                    if tr:
                        add(tr.get("artists"))
                items = sp.next(items) if items.get("next") else None
        pls = sp.next(pls) if pls.get("next") else None
    return names


def fetch_favorites(sp):
    """Favorite artists (ADR-0014): the user's Spotify top artists over the last weeks,
    months and years — what they actually listen to, not every band on a playlist."""
    names = {}
    for tr in ("short_term", "medium_term", "long_term"):
        for a in sp.current_user_top_artists(limit=50, time_range=tr)["items"] or []:
            if a and a.get("name"):
                names.setdefault(a["name"], a.get("id") or "")
    return names


# ---------------------------------------------------- musicbrainz + listenbrainz
# ADR-0013. Last.fm made every read method Pro-only on 2026-12-01 (error 33, HTTP 403),
# which silently starved both the genre gate and discovery. Tags are now MusicBrainz's,
# the Similar-artist graph ListenBrainz's: both free, no key.
#
# Rate limits shape the whole design. MusicBrainz allows 1 req/s and sheds its name
# search in 30-60 s blocks whenever its servers are busy (measured: most of a minute
# can be 503s), so a name search per artist would make a 3k-artist first run take most
# of a day. Hence, cheapest and surest first:
#   mbid:  the artist's Spotify link on MusicBrainz, 100 per request (exact, no
#          same-name guessing) -> name search only for artists without that link
#   tags:  ListenBrainz serves the MusicBrainz tags in bulk, 50 artists per request
#   similar: ListenBrainz, one request per taste artist, cached SIMILAR_TTL_DAYS
MB_URL = "https://musicbrainz.org/ws/2"
LB_URL = "https://api.listenbrainz.org/1"
LB_SIMILAR_URL = "https://labs.api.listenbrainz.org/similar-artists/json"
# The dataset behind ListenBrainz's own "similar artists". It is a named enum value: if
# ListenBrainz retires it, every call answers 400 and the breaker reports that.
LB_ALGORITHM = ("session_based_days_7500_session_300_contribution_5_threshold_10_"
                "limit_100_filter_True_skip_30")
_GAP = {"mb": 1.0, "lb": 0.4}   # MusicBrainz: 1 req/s; ListenBrainz: 30 req per 10 s
_BATCH_URLS, _BATCH_TAGS = 100, 50
_last_call = {"mb": 0.0, "lb": 0.0}


class _Transient(Exception):
    """Worth retrying: the service is busy, not wrong. `wait` carries a Retry-After."""

    def __init__(self, msg, wait=0.0):
        super().__init__(msg)
        self.wait = wait


class SourceDown(Exception):
    """Too many lookups in a row failed: the source is down, blocking us or changed.
    Aborts the taste refresh (the cycle carries on with the cached sets) and is reported
    to the user instead of being retried artist by artist for hours."""


def _brainz_get(which, url, params):
    gap = time.monotonic() - _last_call[which]
    if gap < _GAP[which]:
        time.sleep(_GAP[which] - gap)
    try:
        r = BRAINZ.get(url, params=params, timeout=30)
    finally:
        _last_call[which] = time.monotonic()
    if r.status_code == 404:
        return None
    if r.status_code == 429 or r.status_code >= 500:
        try:
            wait = min(float(r.headers.get("Retry-After") or 0), 60.0)
        except ValueError:
            wait = 0.0
        raise _Transient(f"HTTP {r.status_code}", wait)
    r.raise_for_status()   # any other 4xx is a wrong request: retrying cannot help
    try:
        return r.json()
    except ValueError:
        raise _Transient(f"non-JSON body ({len(r.content)} bytes)")


def _retry(fn, *args, attempts=8):
    # 1+2+4+8+16+30+30 s: patient on purpose — MusicBrainz sheds load in blocks, and a
    # lookup given up is an artist that counts as untagged until the next refresh.
    delay = 1.0
    for i in range(attempts):
        try:
            return fn(*args)
        except (_Transient, requests.ConnectionError, requests.Timeout) as ex:
            if i == attempts - 1:
                raise
            time.sleep(max(delay, getattr(ex, "wait", 0.0)))
            delay = min(delay * 2, 30.0)


def _int(v):
    try:
        return int(v or 0)
    except (TypeError, ValueError):
        return 0


def _scale_tags(votes):
    """[(tag, votes)] -> [(tag, weight)] strongest first, scaled so the top tag is 100 —
    GENRE_MIN_WEIGHT reads the same as it did with Last.fm. MusicBrainz tag counts are
    votes and can be negative (down-voted); those and zero-vote tags are dropped."""
    votes = [(str(n), _int(c)) for n, c in votes if n]
    votes = [(n, c) for n, c in votes if c > 0]
    if not votes:
        return []
    top = max(c for _, c in votes)
    return sorted(((n, round(100 * c / top)) for n, c in votes), key=lambda x: -x[1])[:20]


def _mb_phrase(s):
    return '"' + s.replace("\\", "\\\\").replace('"', '\\"') + '"'


def mb_pick(name, artists):
    """The search hit that IS `name`: same artist_key on its name or one of its aliases.
    Of several same-named artists (MusicBrainz has five bands called Ghost) the one with
    the most tag votes wins — the one people actually listen to — then MusicBrainz's own
    score. None if no hit carries the name: a fuzzy near-miss must not lend its tags."""
    key = artist_key(name)
    hits = []
    for a in artists or []:
        names = [a.get("name")] + [x.get("name") for x in a.get("aliases") or [] if isinstance(x, dict)]
        if a.get("id") and key in {artist_key(n) for n in names if n}:
            hits.append(a)
    if not hits:
        return None
    return max(hits, key=lambda a: (sum(max(_int(t.get("count")), 0) for t in a.get("tags") or []
                                        if isinstance(t, dict)), _int(a.get("score"))))


def mb_search(name):
    """mbid by name, "" if MusicBrainz has no artist of that name. The last resort."""
    q = _mb_phrase(name)
    data = _retry(_brainz_get, "mb", f"{MB_URL}/artist",
                  {"query": f"artist:{q} OR alias:{q}", "fmt": "json", "limit": 10})
    a = mb_pick(name, (data or {}).get("artists"))
    return a["id"] if a else ""


def mb_urls_parse(data):
    """{spotify_id: mbid} from a MusicBrainz url lookup. One resource comes back as a
    bare url object, several as {"urls": [...]}; unknown resources are simply absent. A
    Spotify profile linked to more than one artist is ambiguous and left out."""
    if not isinstance(data, dict):
        return {}
    out = {}
    for u in data["urls"] if "urls" in data else [data]:
        sid = (u.get("resource") or "").rstrip("/").rsplit("/", 1)[-1]
        ids = {(r.get("artist") or {}).get("id") for r in u.get("relations") or []
               if r.get("target-type") == "artist"} - {None}
        if sid and len(ids) == 1:
            out[sid] = ids.pop()
    return out


def mb_by_spotify(spotify_ids):
    params = [("resource", f"https://open.spotify.com/artist/{s}") for s in spotify_ids]
    return mb_urls_parse(_retry(_brainz_get, "mb", f"{MB_URL}/url",
                                params + [("inc", "artist-rels"), ("fmt", "json")]))


def lb_tags_parse(data):
    """{mbid: tags} from ListenBrainz's artist metadata. Unknown mbids are absent."""
    out = {}
    for a in data or []:
        if not isinstance(a, dict):
            continue
        tags = _scale_tags((t.get("tag"), t.get("count")) for t in (a.get("tag") or {}).get("artist") or []
                           if isinstance(t, dict))
        for m in {a.get("artist_mbid"), a.get("mbid")} - {None, ""}:
            out[m] = tags   # both: a merged artist answers under its new mbid
    return out


def lb_tags(mbids):
    return lb_tags_parse(_retry(_brainz_get, "lb", f"{LB_URL}/metadata/artist/",
                                {"artist_mbids": ",".join(mbids), "inc": "tag"}))


def lb_scale(rows):
    """ListenBrainz rows -> [(name, mbid, score)], strongest first. Its scores are raw
    co-listening counts (2060 for Metallica next to Ghost, 41 at a small band's tail), so
    each list is scaled against its own top hit: 1.0 = "the most similar artist there
    is", the scale SIMILAR_SCORE_MIN and SIMILAR_CONSENSUS_SCORE_MIN were set on."""
    out = []
    for r in rows or []:
        if not isinstance(r, dict) or not r.get("name") or not r.get("artist_mbid"):
            continue
        try:
            out.append((str(r["name"]), str(r["artist_mbid"]), float(r.get("score") or 0)))
        except (TypeError, ValueError):
            continue
    out.sort(key=lambda x: -x[2])
    top = out[0][2] if out else 0
    return [(n, m, s / top) for n, m, s in out] if top > 0 else []


def lb_similar(mbid):
    return lb_scale(_retry(_brainz_get, "lb", LB_SIMILAR_URL,
                           {"artist_mbids": mbid, "algorithm": LB_ALGORITHM}))


class _Breaker:
    """Counts requests that still failed after their retries. One is bad luck and only
    costs the artists it was for; LIMIT in a row means the source itself is gone —
    Last.fm going Pro-only cost 13 hours of retries per refresh before anyone noticed."""
    LIMIT = 25

    def __init__(self, source):
        self.source, self.run, self.failed = source, 0, 0

    def ok(self):
        self.run = 0

    def fail(self, ex):
        self.run += 1
        self.failed += 1
        if self.run >= self.LIMIT:
            raise SourceDown(f"{self.source}: {self.LIMIT} requests in a row failed "
                             f"(last: {type(ex).__name__}: {ex})")


class _Progress:
    """Logs "what: i/n" at most every 30 s, so a long first pass is visible in the log
    and the companion app without flooding either when everything comes from cache."""

    def __init__(self, what, total):
        self.what, self.total, self.last = what, total, time.time()

    def step(self, i, failed):
        if time.time() - self.last >= 30:
            self.last = time.time()
            log(f"{self.what}: {i}/{self.total}" + (f", {failed} failed requests" if failed else ""))


def _expired(ts, days, key):
    """Cache age check with a per-key spread of up to +50 %, so a 3k-artist cache filled in
    one first run does not expire in one go a month later and stall that cycle."""
    return _age_hours(ts) >= days * 24 * (1 + (zlib.crc32(key.encode()) % 50) / 100)


def artist_infos(con, artists, what):
    """{name: (mbid, tags)} for [(name, spotify_id, mbid)] (either id may be ""), cached
    in the `mb` table for GENRE_TAGS_TTL_DAYS. mbid "" = MusicBrainz doesn't know the
    artist; that answer is cached too. An artist whose lookup failed is left out — the
    caller counts it as untagged this round — and is never cached. Raises SourceDown."""
    out, todo = {}, []
    for name, sid, mbid in artists:
        key = artist_key(name)
        row = con.execute("SELECT mbid, tags, ts FROM mb WHERE nn=?", (key,)).fetchone()
        # A cached "unknown" is not final when we now hold an mbid to look up directly.
        if row and not _expired(row[2], CFG.genre_tags_ttl_days, key) and (row[0] or not mbid):
            out[name] = (row[0], [tuple(t) for t in json.loads(row[1])])
        else:
            todo.append((name, sid, mbid))
    if not todo:
        return out
    mb, lb = _Breaker("MusicBrainz"), _Breaker("ListenBrainz")
    resolved = {n: m for n, _, m in todo if m}   # name -> mbid, "" = not on MusicBrainz
    failed = set()
    by_sid = [(n, s) for n, s, m in todo if s and not m]
    if by_sid:
        log(f"{what}: looking up {len(by_sid)} Spotify artists on MusicBrainz")
    for i in range(0, len(by_sid), _BATCH_URLS):
        chunk = by_sid[i:i + _BATCH_URLS]
        try:
            found = mb_by_spotify([s for _, s in chunk])
            mb.ok()
        except Exception as ex:
            mb.fail(ex)
            failed.update(n for n, _ in chunk)
            continue
        resolved.update((n, found[s]) for n, s in chunk if s in found)
    search = [n for n, _, _ in todo if n not in resolved and n not in failed]
    if search:
        log(f"{what}: {len(search)} artists without a Spotify link on MusicBrainz — "
            f"searching by name (slow: ~1/s, more while MusicBrainz is busy)")
    progress = _Progress(f"{what}: name search", len(search))
    for i, n in enumerate(search, 1):
        progress.step(i, mb.failed)
        try:
            resolved[n] = mb_search(n)
            mb.ok()
        except Exception as ex:
            mb.fail(ex)
    ids = sorted({m for m in resolved.values() if m})
    tags, lost = {}, set()
    for i in range(0, len(ids), _BATCH_TAGS):
        chunk = ids[i:i + _BATCH_TAGS]
        try:
            tags.update(lb_tags(chunk))
            lb.ok()
        except Exception as ex:
            lb.fail(ex)
            lost.update(chunk)
    for n, m in resolved.items():
        if m in lost:
            continue
        out[n] = (m, tags.get(m, []) if m else [])
        con.execute("INSERT OR REPLACE INTO mb(nn, mbid, tags, ts) VALUES(?, ?, ?, ?)",
                    (artist_key(n), m, json.dumps(out[n][1]), now_iso()))
    return out


def similar_of(con, mbid):
    """ListenBrainz similar artists of one mbid, cached SIMILAR_TTL_DAYS: co-listening
    moves slowly, and without the cache every daily taste refresh re-asks for all of
    them. The whole list is cached; SIMILAR_LIMIT is applied by the caller."""
    row = con.execute("SELECT data, ts FROM lb_similar WHERE mbid=?", (mbid,)).fetchone()
    if row and not _expired(row[1], CFG.similar_ttl_days, mbid):
        return [tuple(x) for x in json.loads(row[0])]
    pairs = lb_similar(mbid)
    con.execute("INSERT OR REPLACE INTO lb_similar(mbid, data, ts) VALUES(?, ?, ?)",
                (mbid, json.dumps(pairs), now_iso()))
    return pairs


def fetch_similar(con, taste_names, ids=None):
    """Similar-artist candidates of the taste set. `ids`: {name: (spotify_id, mbid)}."""
    ids = ids or {}
    infos = artist_infos(con, [(n, *ids.get(n, ("", ""))) for n in taste_names], "similar")
    cand, unknown, lb = {}, 0, _Breaker("ListenBrainz")
    progress = _Progress("similar artists", len(taste_names))
    for i, artist in enumerate(taste_names, 1):
        progress.step(i, lb.failed)
        mbid = infos.get(artist, ("", []))[0]
        if not mbid:
            unknown += 1    # not on MusicBrainz (or its lookup failed): no similar list
            continue
        try:
            pairs = similar_of(con, mbid)
            lb.ok()
        except Exception as ex:
            # One artist that still fails after retries is skipped, not fatal: a partial
            # Similar set is far better than falling back to cached taste.
            lb.fail(ex)
            continue
        for name, sim_mbid, score in pairs[:CFG.similar_limit]:
            nn = normalize(name)
            if not nn:
                continue
            e = cand.setdefault(nn, {"name": name, "mbid": sim_mbid, "sources": set(), "score": 0.0})
            e["sources"].add(artist)
            e["score"] = max(e["score"], score)
    log(f"similar artists: {len(taste_names)} taste artists -> {len(cand)} candidates"
        + (f", {unknown} without an mbid" if unknown else "")
        + (f", {lb.failed} failed requests" if lb.failed else ""))
    return cand


def high_confidence(cand, taste_norm):
    """ADR-0002: keep a similar artist iff it's strongly similar to one taste artist
    (score≥SIMILAR_SCORE_MIN) OR moderately similar to several (consensus≥N AND
    score≥SIMILAR_CONSENSUS_SCORE_MIN) — and not already taste. The consensus score
    floor stops mere list-tail co-occurrence from qualifying a band; without it a large
    taste set inflates discovery to ~5x its size (13k+ from 2.4k artists). e["score"] is
    the max match across sources, so the floor asks "similar to at least one of them for
    real", not just "appeared near the bottom of two lists"."""
    out = {}
    for nn, e in cand.items():
        if nn in taste_norm:
            continue
        strong = e["score"] >= CFG.score_min
        consensus = len(e["sources"]) >= CFG.consensus and e["score"] >= CFG.consensus_score_min
        if strong or consensus:
            out[nn] = {"name": e["name"], "mbid": e.get("mbid", ""), "sources": sorted(e["sources"])}
    return out


# --------------------------------------------------------------- genre gate
# ADR-0010. The Spotify taste set is everything the account ever touched — party
# playlists, pop, hip-hop — and without a gate all of it (plus its similar artists) is
# matched against Eventim, which has no genre notion of its own. So every artist, taste
# and similar alike, must look like rock/metal on MusicBrainz before it may match anything.
def _tag_kind(tag):
    t = tag.lower().strip()
    if any(k in t for k in CFG.genre_lookalike):
        return None
    if any(k in t for k in CFG.genre_allow):
        return "allow"   # checked before block: "pop punk", "rap metal", "folk rock" are ours
    if any(k in t for k in CFG.genre_block):
        return "block"
    return None


def genre_verdict(tags):
    """True = rock/metal, False = something else, None = no tags (unknown).
    Rock/metal means: the strongest allowed tag is a real tag (>= GENRE_MIN_WEIGHT of 100),
    not a stray one, AND no blocked genre outweighs it. The second half is what keeps out
    the pop act that also carries "pop rock" somewhere down its list."""
    if not tags:
        return None
    allow = max((w for n, w in tags if _tag_kind(n) == "allow"), default=0)
    block = max((w for n, w in tags if _tag_kind(n) == "block"), default=0)
    return allow >= CFG.genre_min_weight and allow >= block


def artist_key(name):
    """Row key for per-artist tables. normalize() is "" for non-Latin names, so fall back
    to the lowercased name there instead of collapsing them all onto one row."""
    return normalize(name) or (name or "").strip().lower()


def genre_gate(con, names, what, overrides=None, ids=None):
    """{name: "pass" | "untagged" | "drop"} for every name. "untagged" artists are kept
    for the release feed only, where a Metal Archives hit is itself the genre proof; the
    concert feed has no such proof and drops them (see cycle). A manual override
    (ADR-0011) beats the tags either way; with GENRE_FILTER off only overrides apply.
    `ids`: {name: (spotify_id, mbid)}, whatever is known — see artist_infos."""
    overrides, ids = overrides or {}, ids or {}
    mode = {n: (overrides.get(artist_key(n)) or {}).get("mode") for n in names}
    ask = [n for n in names if mode[n] not in ("block", "allow") and CFG.genre_filter]
    infos = artist_infos(con, [(n, *ids.get(n, ("", ""))) for n in ask], what)
    out = {}
    for name in names:
        if mode[name] == "block":
            out[name] = "drop"
        elif mode[name] == "allow" or not CFG.genre_filter:
            out[name] = "pass"
        else:
            verdict = genre_verdict(infos[name][1]) if name in infos else None
            out[name] = {True: "pass", False: "drop", None: "untagged"}[verdict]
    n = {v: sum(1 for x in out.values() if x == v) for v in ("pass", "untagged", "drop")}
    failed = len(ask) - sum(1 for x in ask if x in infos)
    log(f"genre gate ({what}): {len(out)} artists -> {n['pass']} rock/metal, "
        f"{n['untagged']} untagged (releases only), {n['drop']} dropped"
        + (f", {failed} lookups failed" if failed else ""))
    return out


# ------------------------------------------------------- metal archives scan
_A_RE = re.compile(r'<a[^>]*href="([^"]+)"[^>]*>(.*?)</a>', re.I | re.S)
_TAG_RE = re.compile(r"<[^>]+>")
_last_ma = [0.0]


def _text(frag):
    return html.unescape(_TAG_RE.sub("", frag or "")).strip()


def ma_get(url, params):
    # ADR-0003: curl_cffi (Chrome TLS impersonation) clears Cloudflare; ~1 req/s
    # throttle keeps us polite. A mid-run failure aborts the cycle and retries next
    # scan — the 6h cycle is our backoff (ADR-0003). If MA blocks this too, there is
    # no supported alternative for metal-specific release data — revisit the source.
    gap = time.monotonic() - _last_ma[0]
    if gap < 1.0:
        time.sleep(1.0 - gap)
    r = MA_SESSION.get(url, params=params, timeout=30)
    _last_ma[0] = time.monotonic()
    r.raise_for_status()
    return r


def parse_row(row):
    # aaData cols: band-anchor(s), album-anchor, type, genre, date, date-added.
    # Split releases carry MULTIPLE band anchors in col 0 — parse them all so a band
    # listed second on a split still matches (review #6; CONTEXT counts splits).
    try:
        pairs = [(html.unescape(t).strip(), href) for href, t in _A_RE.findall(row[0])] or [(_text(row[0]), "")]
        pairs = [(b, u) for b, u in pairs if b]
        bands = [b for b, _ in pairs]
        am = _A_RE.search(row[1])
        album_url = am.group(1) if am else ""
        if not bands or not album_url:
            return None
        return {
            "band": " / ".join(bands),
            "bands": bands,
            "band_urls": [u for _, u in pairs],   # ADR-0020: which band of that name
            "album": html.unescape(am.group(2)).strip() if am else _text(row[1]),
            "url": album_url,
            "type": _text(row[2]) if len(row) > 2 else "",
            "genre": _text(row[3]) if len(row) > 3 else "",
            "date": _text(row[4]) if len(row) > 4 else "",
        }
    except Exception:
        return None


def scan_releases(from_date=None, to_date=None):
    # Window = [today - MA_LOOKBACK_DAYS, today + NOTIFY_LEAD_DAYS]. Default is
    # [today-3, today+7]: releases dropping within the next week, plus a few days back as
    # a downtime margin (ADR-0018; MA also adds releases after their date). MA filters
    # server-side, so far-future releases aren't returned until they enter the window
    # (verified); past windows work too (the one-time backfill uses one).
    today = datetime.date.today()
    from_date = from_date or (today - datetime.timedelta(days=CFG.lookback)).isoformat()
    to_date = to_date or (today + datetime.timedelta(days=CFG.lead_days)).isoformat()
    releases, start, saw_rows = [], 0, False
    while True:
        j = ma_get("https://www.metal-archives.com/release/ajax-upcoming/json/1", {
            "sEcho": 1, "iDisplayStart": start, "iDisplayLength": 100,
            "fromDate": from_date, "toDate": to_date}).json()
        rows = j.get("aaData", [])
        saw_rows = saw_rows or bool(rows)
        releases += [r for r in (parse_row(x) for x in rows) if r]
        start += 100
        if not rows or start >= j.get("iTotalRecords", 0):
            break
    # review #4: rows came back but nothing parsed => markup changed. Raise so the
    # error path alerts instead of the service silently going dark.
    if saw_rows and not releases:
        raise RuntimeError("Metal Archives returned rows but none parsed — markup changed?")
    # review #9: a live feed can repeat a row across page boundaries; dedup by URL.
    seen, uniq = set(), []
    for r in releases:
        if r["url"] not in seen:
            seen.add(r["url"])
            uniq.append(r)
    return uniq


def release_key(band, title):
    """A Release's identity across feeds (ADR-0018): band + title without an edition or
    version suffix, so Metal Archives' "Stricken" and Spotify's "Stricken (Deluxe)" are
    one Release."""
    base = re.split(r" - | \(| \[", title or "")[0]
    return artist_key(band) + "|" + (normalize(base) or normalize(title))


def release_keys(con):
    """{release_key: item id} of every recorded Release."""
    out = {}
    for iid, data in con.execute("SELECT id, data FROM items WHERE kind='release'"):
        d = json.loads(data)
        for b in item_artists(d):
            out.setdefault(release_key(b, d.get("album") or ""), iid)
    return out


def drop_duplicates(con, rels):
    """The Releases another feed recorded already, under another id, are marked seen and
    left out: one Release, one entry, one notification."""
    have, out = release_keys(con), []
    for r in rels:
        other = {have.get(release_key(b, r["album"])) for b in r.get("bands") or [r["band"]]} - {None}
        if other and r["url"] not in other:
            mark_seen(con, r["url"])
        else:
            out.append(r)
    return out


# ------------------------------------------------------------------ namesakes
# ADR-0020. Metal Archives has many bands of one name (four called Witchcraft), and a
# Release matched by name alone may be another band's. MusicBrainz links most metal
# artists to their Metal Archives page: where it does, only that page's Releases count.
NAMESAKE_LOOKUPS = 150   # MusicBrainz artist lookups per cycle (1/s); the rest waits
_MA_BAND_RE = re.compile(r"metal-archives\.com/(?:bands/[^/?#]+/|band\.php\?id=)(\d+)")


def ma_band_id(url):
    m = _MA_BAND_RE.search(url or "")
    return m.group(1) if m else ""


def mb_ma_links(mbid):
    """The Metal Archives band ids MusicBrainz links the artist to (often none)."""
    data = _retry(_brainz_get, "mb", f"{MB_URL}/artist/{mbid}", {"inc": "url-rels", "fmt": "json"},
                  attempts=3)
    return sorted({ma_band_id((r.get("url") or {}).get("resource")) for r in (data or {}).get("relations") or []}
                  - {""})


class Namesakes:
    """namesake(artist key, MA band page URL) -> True when MusicBrainz links the artist
    to other Metal Archives pages than this one. Unknown (no mbid, no link, no band URL,
    lookup budget spent or MusicBrainz down) -> False: matched by name as before."""

    def __init__(self, con, budget=NAMESAKE_LOOKUPS):
        self.con, self.budget = con, budget
        self.breaker, self.down, self.looked = _Breaker("MusicBrainz"), False, 0

    def links(self, mbid):
        row = self.con.execute("SELECT ids, ts FROM ma_links WHERE mbid=?", (mbid,)).fetchone()
        if row and not _expired(row[1], CFG.genre_tags_ttl_days, mbid):
            return json.loads(row[0])
        if self.down or self.looked >= self.budget:
            return json.loads(row[0]) if row else []
        self.looked += 1
        try:
            ids = mb_ma_links(mbid)
            self.breaker.ok()
        except Exception as ex:
            try:
                self.breaker.fail(ex)
            except SourceDown:
                self.down = True
            return json.loads(row[0]) if row else []
        self.con.execute("INSERT OR REPLACE INTO ma_links(mbid, ids, ts) VALUES(?, ?, ?)",
                         (mbid, json.dumps(ids), now_iso()))
        return ids

    def __call__(self, key, url):
        band = ma_band_id(url)
        row = self.con.execute("SELECT mbid FROM mb WHERE nn=?", (key,)).fetchone() if band else None
        if not row or not row[0]:
            return False
        ids = self.links(row[0])
        return bool(ids) and band not in ids


def attach_band_urls(con):
    """Once (ADR-0020): Releases recorded before the band URLs were kept get them from a
    fresh scan of the backfill window, so their namesakes can be found too."""
    if kv_get(con, "ma_band_urls_attached"):
        return
    today = datetime.date.today()
    try:
        rels = scan_releases((today - datetime.timedelta(days=BACKFILL_DAYS)).isoformat(),
                             (today + datetime.timedelta(days=CFG.lead_days)).isoformat())
    except Exception as ex:
        log(f"namesakes: Metal Archives failed ({type(ex).__name__}: {ex}); retrying next cycle")
        return
    urls = {r["url"]: r["band_urls"] for r in rels if r.get("band_urls")}
    n = 0
    for iid, data in con.execute("SELECT id, data FROM items WHERE kind='release'").fetchall():
        d = json.loads(data)
        if iid in urls and not d.get("band_urls"):
            d["band_urls"] = urls[iid]
            con.execute("UPDATE items SET data=? WHERE id=?", (json.dumps(d), iid))
            n += 1
    kv_set(con, "ma_band_urls_attached", True)
    log(f"namesakes: band pages added to {n} recorded releases")


def prune_namesakes(con, taste_norm, similar, namesake):
    """Take Metal Archives Releases out of the Match list whose every matching band
    turned out to be a namesake. They stay seen: never announced again either."""
    gone = []
    for iid, title, data in con.execute(
            "SELECT id, title, data FROM items WHERE kind='release' AND id LIKE '%metal-archives.com%'").fetchall():
        d = json.loads(data)
        if not d.get("band_urls"):
            continue
        rel = {"bands": d.get("bands") or [], "band_urls": d["band_urls"]}
        if not any(match([rel], taste_norm, similar, namesake)):
            if any(any(normalize(b) in s for s in (taste_norm, similar)) for b in rel["bands"]):
                gone.append((iid, title))
    for iid, _ in gone:
        con.execute("DELETE FROM items WHERE id=?", (iid,))
    if gone:
        log(f"namesakes: {len(gone)} releases by other bands of the same name removed "
            f"(e.g. {', '.join(t for _, t in gone[:3])})")


def match(releases, taste_norm, similar, namesake=None):
    """(known, discovery) by band name. `namesake(key, band page URL)` may veto a name
    match: the band on Metal Archives is another one of that name (ADR-0020)."""
    known, disc = [], []
    for rel in releases:
        bands = rel.get("bands") or [rel.get("band", "")]
        urls = rel.get("band_urls") or []
        norms = [n for n, u in ((normalize(b), urls[i] if i < len(urls) else "") for i, b in enumerate(bands))
                 if n and not (namesake and (n in taste_norm or n in similar) and namesake(n, u))]
        if any(n in taste_norm for n in norms):
            known.append(rel)
        else:
            hit = next((n for n in norms if n in similar), None)
            if hit:
                disc.append(dict(rel, sources=similar[hit]["sources"]))
    return known, disc


# --------------------------------------------------------- eventim concert scan
# ADR-0008. Eventim mirrors the MA scan: pull the local concert feed (bounded by
# CONCERT_CITIES + a date window), then name-match performers against the same taste
# and similar sets. The API filters by city (no working radius); every performer is in
# attractions[], which is what we match — tribute acts ("SaD - Metallica Tribute")
# normalize to a distinct string and so never false-match a real band.
EVENTIM_URL = "https://public-api.eventim.com/websearch/search/api/exploration/v1/products"
_last_eventim = [0.0]


def eventim_get(params):
    # ~1 req/s throttle, same courtesy as the MA scrape.
    gap = time.monotonic() - _last_eventim[0]
    if gap < 1.0:
        time.sleep(1.0 - gap)
    r = EVENTIM_SESSION.get(EVENTIM_URL, params=params, timeout=30)
    _last_eventim[0] = time.monotonic()
    r.raise_for_status()
    return r


def parse_event(prod):
    # Pull the fields we notify on. attractions[].name are the performers (match keys);
    # `name` is the event title (display fallback when attractions is empty).
    try:
        le = (prod.get("typeAttributes") or {}).get("liveEntertainment") or {}
        loc = le.get("location") or {}
        acts = [html.unescape((a.get("name") or "")).strip()
                for a in (prod.get("attractions") or []) if a.get("name")]
        acts = [a for a in acts if a]
        pid = str(prod.get("productId") or "")
        url = prod.get("link") or ""
        if not pid or not url:
            return None
        city = (loc.get("city") or "").strip()
        date = (le.get("startDate") or "")[:10]  # YYYY-MM-DD
        # The full start (with time and offset) is what the app's calendar entry uses;
        # Eventim gives "…T00:00:00…" when it has no time, which means unknown.
        start = (le.get("startDate") or "").strip()
        if not re.fullmatch(r"\d{4}-\d\d-\d\dT\d\d:\d\d(:\d\d)?([+-]\d\d:\d\d|Z)?", start) \
                or start[11:16] == "00:00":
            start = ""
        # Identity is the SHOW, not the ticket product: Eventim sells one gig as several
        # productIds (GA / VIP / lineup variants), so dedup/seen key on date+city+headliner,
        # not productId — otherwise one concert fires N near-identical pushes. Normalized so
        # minor string drift doesn't resurrect a show. Falls back to productId when there's
        # no performer to key on (those never match a taste anyway). "eventim:" namespaces it
        # so a concert id never collides with a release URL in the shared `seen` table.
        primary = normalize(acts[0]) if acts else normalize(prod.get("name") or "")
        key = f"{date}|{normalize(city)}|{primary}" if primary else f"pid|{pid}"
        return {
            "id": "eventim:" + key,
            "acts": acts,
            "title": (prod.get("name") or "").strip(),
            "city": city,
            "venue": (loc.get("name") or "").strip(),
            "date": date,
            "start": start,
            "url": url,
        }
    except Exception:
        return None


def scan_concerts():
    # Window = [today, today + CONCERT_LOOKAHEAD_DAYS] across CONCERT_CITIES (union).
    # Returns [] when disabled (no cities configured).
    #
    # Pagination is by DATE CURSOR, not page number: Eventim's `page` param is a verified
    # no-op (every page returns the same first 50) and `top` caps at 50. So we sort DateAsc
    # and advance `date_from` to the last date of each batch. Boundary-date events reappear
    # across batches; dedup by id absorbs the overlap.
    if not CFG.concert_cities:
        return []
    today = datetime.date.today()
    to_date = (today + datetime.timedelta(days=CFG.concert_lookahead)).isoformat()
    cities = ",".join(CFG.concert_cities)
    cursor, saw_rows = today.isoformat(), False
    by_id = {}
    for _ in range(CFG.concert_max_pages):
        j = eventim_get({
            "webId": CFG.eventim_webid, "language": CFG.eventim_lang,
            "page": 1, "top": 50, "sort": "DateAsc",             # 50 is the API's hard ceiling
            "categories": CFG.eventim_category, "city_names": cities,
            "date_from": cursor, "date_to": to_date}).json()
        prods = j.get("products", [])
        saw_rows = saw_rows or bool(prods)
        parsed = [e for e in (parse_event(p) for p in prods) if e]
        for e in parsed:
            prev = by_id.get(e["id"])
            if prev is None or len(e["acts"]) > len(prev["acts"]):
                by_id[e["id"]] = e   # collapse ticket-product variants; keep the fullest lineup
        if len(prods) < 50:
            break                                                # short batch => window exhausted
        dates = sorted(e["date"] for e in parsed if e["date"])
        last = dates[-1] if dates else ""
        if not last or last <= cursor:
            # A full batch all on one day (>50 shows) can't advance the cursor. Ask for that
            # day city by city instead (a festival day fills one batch across six cities),
            # then step past it. Only a single city with >50 shows on one day still loses some.
            for city in CFG.concert_cities:
                prods = eventim_get({
                    "webId": CFG.eventim_webid, "language": CFG.eventim_lang,
                    "page": 1, "top": 50, "sort": "DateAsc",
                    "categories": CFG.eventim_category, "city_names": city,
                    "date_from": cursor, "date_to": cursor}).json().get("products", [])
                for e in (parse_event(p) for p in prods):
                    if e and (e["id"] not in by_id or len(e["acts"]) > len(by_id[e["id"]]["acts"])):
                        by_id[e["id"]] = e
                if len(prods) >= 50:
                    log(f"concerts: >50 shows in {city} on {cursor}; some may be skipped")
            cursor = (datetime.date.fromisoformat(cursor) + datetime.timedelta(days=1)).isoformat()
        else:
            cursor = last
        if cursor > to_date:
            break
    else:
        log(f"concerts: hit request cap ({CFG.concert_max_pages}); farthest-future shows skipped")
    # Mirror the MA guard: rows came back but nothing parsed => Eventim changed its shape.
    if saw_rows and not by_id:
        raise RuntimeError("Eventim returned products but none parsed — API shape changed?")
    return sorted(by_id.values(), key=lambda e: e["date"])


def match_concerts(events, taste_norm, similar):
    # Same known/discovery split as releases, keyed on performer names.
    known, disc = [], []
    for ev in events:
        norms = [n for n in (normalize(a) for a in ev.get("acts", [])) if n]
        if any(n in taste_norm for n in norms):
            known.append(ev)
        else:
            hit = next((n for n in norms if n in similar), None)
            if hit:
                disc.append(dict(ev, sources=similar[hit]["sources"]))
    return known, disc


# --------------------------------------------------------------------- state
def db(path=None):
    # Autocommit + WAL: the companion API (ADR-0011) reads and writes this file from its
    # own threads while a cycle is running, and a first taste build can spend a long time
    # in MusicBrainz calls — it must never sit on a write lock for that long. Every
    # statement commits on its own; the few multi-statement updates open an explicit BEGIN.
    con = sqlite3.connect(path or CFG.db, timeout=30, isolation_level=None)
    con.execute("PRAGMA journal_mode=WAL")
    con.execute("CREATE TABLE IF NOT EXISTS seen(id TEXT PRIMARY KEY, ts TEXT)")
    con.execute("CREATE TABLE IF NOT EXISTS kv(k TEXT PRIMARY KEY, v TEXT)")
    # ADR-0013: per-artist MusicBrainz answers (mbid + tags) and ListenBrainz similar
    # lists. The Last.fm tag cache they replace is dropped.
    con.execute("DROP TABLE IF EXISTS tags")
    con.execute("CREATE TABLE IF NOT EXISTS mb(nn TEXT PRIMARY KEY, mbid TEXT, tags TEXT, ts TEXT)")
    con.execute("CREATE TABLE IF NOT EXISTS lb_similar(mbid TEXT PRIMARY KEY, data TEXT, ts TEXT)")
    # ADR-0020: the Metal Archives band ids MusicBrainz links an artist to ("[]": none)
    con.execute("CREATE TABLE IF NOT EXISTS ma_links(mbid TEXT PRIMARY KEY, ids TEXT, ts TEXT)")
    # ADR-0011: what the companion app shows and steers.
    con.execute("CREATE TABLE IF NOT EXISTS items(id TEXT PRIMARY KEY, kind TEXT, match TEXT, "
                "title TEXT, date TEXT, url TEXT, notified INTEGER, data TEXT, ts TEXT)")
    con.execute("CREATE INDEX IF NOT EXISTS items_ts ON items(ts)")
    # ADR-0012: when the Notification went out — the cursor the app polls on. Added after
    # the table first shipped, hence the ALTER.
    if "notified_at" not in [r[1] for r in con.execute("PRAGMA table_info(items)")]:
        try:
            con.execute("ALTER TABLE items ADD COLUMN notified_at TEXT")
        except sqlite3.OperationalError:
            pass  # another connection added it between the check and the ALTER
    # The app can hide a match it doesn't care about; it stays recorded (and deduped).
    if "hidden" not in [r[1] for r in con.execute("PRAGMA table_info(items)")]:
        try:
            con.execute("ALTER TABLE items ADD COLUMN hidden INTEGER NOT NULL DEFAULT 0")
        except sqlite3.OperationalError:
            pass
    # ADR-0015: Spotify artist id per artist key (tracks NULL: not looked up yet; the two
    # track URIs found with it are kept, but no longer feed a playlist since ADR-0017).
    con.execute("CREATE TABLE IF NOT EXISTS spotify(nn TEXT PRIMARY KEY, id TEXT, tracks TEXT, ts TEXT)")
    # ADR-0018/0019: when the artist's releases were last checked (NULL: never), and the
    # date of the newest one seen then.
    for col in ("checked", "latest"):
        try:
            con.execute(f"ALTER TABLE spotify ADD COLUMN {col} TEXT")
        except sqlite3.OperationalError:
            pass
    # ADR-0017: per Release (item id) its Spotify album and the tracks the playlist takes
    # from it ("[]": not on Spotify, at least not yet).
    con.execute("CREATE TABLE IF NOT EXISTS spotify_albums(item TEXT PRIMARY KEY, album TEXT, tracks TEXT, ts TEXT)")
    # Search in the Match list: normalized title + artists + venue/city/album, so "kreator"
    # finds a support act and "koln" finds "Köln".
    con.create_function("rd_text", 2, search_text, deterministic=True)
    con.execute("CREATE TABLE IF NOT EXISTS overrides(nn TEXT PRIMARY KEY, name TEXT, "
                "mode TEXT, ts TEXT)")
    con.execute("CREATE TABLE IF NOT EXISTS artists(nn TEXT PRIMARY KEY, name TEXT, role TEXT, "
                "verdict TEXT, sources TEXT)")
    return con


def item_artists(data):
    """The artists of a recorded match: a concert's acts or a release's bands."""
    return data.get("acts") or data.get("bands") or []


def search_text(title, data):
    try:
        d = json.loads(data or "{}")
    except ValueError:
        d = {}
    parts = [title or ""] + item_artists(d) + [d.get(k) or "" for k in ("venue", "city", "album")]
    return " ".join(normalize(p) for p in parts if p)


def get_overrides(con):
    """{artist_key: {"name", "mode"}} — mode "allow" (always rock/metal, and followed even
    if Spotify doesn't know the artist) or "block" (never matches anything)."""
    return {nn: {"name": name, "mode": mode} for nn, name, mode
            in con.execute("SELECT nn, name, mode FROM overrides")}


_MONTHS = {m: i + 1 for i, m in enumerate(
    "january february march april may june july august september october november december".split())}


def ma_date_iso(text):
    """Metal Archives prints 'April 14th, 2023'; the feed wants something sortable."""
    m = re.match(r"\s*([A-Za-z]+)\s+(\d{1,2})\w*,\s*(\d{4})", text or "")
    month = _MONTHS.get(m.group(1).lower()) if m else None
    return f"{m.group(3)}-{month:02d}-{int(m.group(2)):02d}" if month else ""


def record_item(con, kind, match_kind, x, notified):
    """Remember a matched Release/Concert so the companion app can list it. First sight
    wins (`ts` is when we first saw it); `notified` only ever flips to 1."""
    if kind == "release":
        d = x.get("date", "")
        iid, title = x["url"], f"{x['band']} – {x['album']}"
        date = d if re.fullmatch(r"\d{4}-\d\d-\d\d", d or "") else ma_date_iso(d)
        data = {k: x.get(k) for k in ("bands", "album", "type", "genre", "date", "band_urls")}
        if not data["band_urls"]:
            del data["band_urls"]
        url = x["url"]
    else:
        iid, title, date, url = x["id"], _concert_title(x), x.get("date", ""), x["url"]
        data = {k: x.get(k) for k in ("acts", "title", "city", "venue")}
        if x.get("start"):
            data["start"] = x["start"]
    data["sources"] = x.get("sources", [])
    con.execute("INSERT OR IGNORE INTO items(id, kind, match, title, date, url, notified, data, ts) "
                "VALUES(?, ?, ?, ?, ?, ?, 0, ?, ?)",
                (iid, kind, match_kind, title, date, url, json.dumps(data), now_iso()))
    if data.get("start"):
        # Concerts are re-recorded every scan: fill in the start time for items recorded
        # before it was kept, and follow a show moved to another hour.
        con.execute("UPDATE items SET data=json_set(data, '$.start', ?) "
                    "WHERE id=? AND json_extract(data, '$.start') IS NOT ?", (data["start"], iid, data["start"]))
    if notified:
        con.execute("UPDATE items SET notified=1, notified_at=? WHERE id=? AND notified=0",
                    (now_iso(), iid))


def seen_has(con, rid):
    return con.execute("SELECT 1 FROM seen WHERE id=?", (rid,)).fetchone() is not None


def mark_seen(con, rid):
    con.execute("INSERT OR IGNORE INTO seen(id, ts) VALUES(?, ?)", (rid, now_iso()))


def kv_get(con, k):
    row = con.execute("SELECT v FROM kv WHERE k=?", (k,)).fetchone()
    return json.loads(row[0]) if row else None


def kv_set(con, k, v):
    con.execute("INSERT OR REPLACE INTO kv(k, v) VALUES(?, ?)", (k, json.dumps(v)))


def _age_hours(ts):
    try:
        t = datetime.datetime.fromisoformat(ts)
        if t.tzinfo is None:
            t = t.replace(tzinfo=datetime.timezone.utc)
        return (datetime.datetime.now(datetime.timezone.utc) - t).total_seconds() / 3600
    except Exception:
        return 1e9


# ---------------------------------------------------------------------- ntfy
def notify(title, message, url=None, tags=None):
    """Returns True on delivery. Callers only mark a release seen when this is True,
    so an ntfy outage retries next cycle instead of burying releases (review #1)."""
    if not CFG.ntfy_topic:
        # ADR-0012: no ntfy configured — the companion app is the notification channel.
        # "Delivered" then means "recorded for the app to pick up", so report success.
        return True
    payload = {"topic": CFG.ntfy_topic, "title": title, "message": message}
    if url:
        payload["click"] = url
    if tags:
        payload["tags"] = tags
    try:
        requests.post(CFG.ntfy_url, json=payload, timeout=15).raise_for_status()
        return True
    except Exception as ex:
        log(f"ntfy push failed: {ex}")
        return False


def _meta(r):
    return " · ".join(p for p in (r["type"], r["genre"], r["date"]) if p)


def _concert_title(e):
    return f"{e['acts'][0] if e['acts'] else e['title']} live in {e['city']}"


def _concert_body(e):
    acts = ", ".join(e["acts"]) if e.get("acts") else e.get("title", "")
    where = " · ".join(p for p in (e.get("venue", ""), e.get("city", "")) if p)
    return " · ".join(p for p in (acts, where, e.get("date", "")) if p)


def wants_notice(match_kind, artists, sources, favorites):
    """NOTIFY_FILTER (ADR-0014): is this new match announced, or only listed?"""
    if CFG.notify_filter == "favorites":
        return bool(norm_set(artists) & favorites)
    if CFG.notify_filter == "strong":
        return match_kind == "known" or len(sources or []) >= STRONG_SOURCES
    return True


BUNDLE_MIN = 4     # this many Notifications from one scan go out as one message
BUNDLE_LINES = 12


def _announce(con, kind, entries):
    """Announce the new matches of one scan: [(match kind, item, artists, title, body,
    tags)]. NOTIFY_FILTER leaves some out: those are only listed (marked seen). From
    BUNDLE_MIN on, the rest goes out as one message naming them all (ADR-0019), else one
    message each. An item is marked seen only once its message is out, so an ntfy outage
    retries it next cycle. Returns how many were only listed."""
    favorites = norm_set(kv_get(con, "favorites") or [])
    quiet, loud = 0, []
    for e in entries:
        match_kind, x, artists = e[:3]
        if wants_notice(match_kind, artists, x.get("sources"), favorites):
            loud.append(e)
        else:
            mark_seen(con, x["url"] if kind == "release" else x["id"])
            quiet += 1

    def sent(group):
        for match_kind, x, *_ in group:
            mark_seen(con, x["url"] if kind == "release" else x["id"])
            record_item(con, kind, match_kind, x, True)

    if len(loud) >= BUNDLE_MIN:
        lines = [f"• {title}" for _, _, _, title, _, _ in loud[:BUNDLE_LINES]]
        if len(loud) > BUNDLE_LINES:
            lines.append(f"… and {len(loud) - BUNDLE_LINES} more")
        noun = "releases" if kind == "release" else "concerts"
        if notify(f"{len(loud)} new {noun}", "\n".join(lines),
                  tags=["guitar"] if kind == "release" else ["stadium"]):
            sent(loud)
        return quiet
    for e in loud:
        _, x, _, title, body, tags = e
        if notify(title, body, url=x["url"], tags=tags):
            sent([e])
    return quiet


# ------------------------------------------------------------- spotify sync
# ADR-0015, ADR-0017. Spotify ids for Discovery artists (the app links to them), and the
# Release playlist: two tracks of every matched Release out in the last 90 days, taken
# from the album itself. Spotify's February 2026 API has no top tracks and no
# popularity; album search, Get Album Tracks and Change Playlist Details remain.
PLAYLIST_NAME = "Release Discovery · Neue Releases"
PLAYLIST_DESCRIPTION = ("Je zwei Songs aus den neuen Releases deiner Bands und deiner "
                        "Entdeckungen der letzten 3 Monate. Wird automatisch aktualisiert.")
PLAYLIST_DAYS = 90        # Releases out this many days ago at most feed the playlist
PLAYLIST_TRACKS = 2       # per Release; 50 Releases fill Spotify's 100-item replace
INTRO_MS = 90_000         # shorter album tracks are intros/interludes, skipped if possible
SPOTIFY_LOOKUPS = 60      # artist searches per cycle at most; the rest waits
ALBUM_LOOKUPS = 30        # album searches per cycle at most
ALBUM_RETRY_HOURS = 48    # a Release not (yet) on Spotify is searched again after this
SPOTIFY_TTL_DAYS = 30
# A fixed market: market=from_token would need the user-read-private scope, which the
# token does not have (403 "Insufficient client scope"). The concerts are German anyway.
SPOTIFY_MARKET = "DE"


def name_keys(name):
    """A band's name and its short form without a trailing "& The …" / "and the …"
    ("Uncle Acid & The Deadbeats" ~ "Uncle Acid"), normalized."""
    short = re.split(r"\s+(?:&|and|\+)\s+(?:the|his|her)\s+", name or "", maxsplit=1, flags=re.I)[0]
    return {k for k in (normalize(name), normalize(short)) if k}


def same_artist(a, b):
    """Two spellings of one band name: equal, or one is the other's short form."""
    ka, kb = name_keys(a), name_keys(b)
    return normalize(a) in kb or normalize(b) in ka


def spotify_pick(tracks, name, known_id=""):
    """(artist id, up to PLAYLIST_TRACKS track URIs) from a track search. Only tracks the
    artist leads count, one per title, so a remaster or live cut doesn't take a slot."""
    aid = known_id
    for t in tracks if not aid else ():
        aid = next((a["id"] for a in (t or {}).get("artists") or []
                    if a.get("id") and same_artist(a.get("name"), name)), "")
        if aid:
            break
    if not aid:
        return "", []
    uris, titles = [], set()
    for t in tracks:
        arts = (t or {}).get("artists") or []
        if not arts or arts[0].get("id") != aid or not t.get("uri"):
            continue
        title = normalize(re.split(r" - | \(", t.get("name") or "")[0])
        if title not in titles:
            titles.add(title)
            uris.append(t["uri"])
        if len(uris) == PLAYLIST_TRACKS:
            break
    return aid, uris


def spotify_lookup(sp, name, known_id=""):
    res = sp.search(q='artist:"%s"' % name.replace('"', " "), type="track", limit=10,
                    market=SPOTIFY_MARKET)
    return spotify_pick(((res or {}).get("tracks") or {}).get("items") or [], name, known_id)


def album_pick(albums, band, title):
    """The Spotify album of a Release from an album search: by the band (normalized
    name), titled the same — or the same plus an edition suffix ("… (Deluxe)")."""
    tkey = normalize(title)
    if not normalize(band) or not tkey:
        return None
    best = None
    for a in albums:
        if not a or not any(same_artist(x.get("name"), band) for x in a.get("artists") or []):
            continue
        name = normalize(a.get("name"))
        if name == tkey:
            return a
        if best is None and name.startswith(tkey):
            best = a
    return best


def album_tracks_pick(tracks, n=PLAYLIST_TRACKS):
    """n track URIs off an album in running order, skipping intros where it has enough
    full-length tracks."""
    tracks = sorted((t for t in tracks if t and t.get("uri")),
                    key=lambda t: (t.get("disc_number") or 1, t.get("track_number") or 0))
    full = [t for t in tracks if (t.get("duration_ms") or 0) >= INTRO_MS]
    return [t["uri"] for t in (full if len(full) >= min(n, len(tracks)) else tracks)[:n]]


SPOTIFY_ALBUM_URL = "https://open.spotify.com/album/"


def release_album(sp, band, title, album_id=""):
    """(album id, track URIs) of a Release on Spotify, or ("", []) when it isn't there.
    A Release from the Spotify feed brings its album id; the others are searched."""
    if not album_id:
        q = 'album:"%s" artist:"%s"' % (title.replace('"', " "), band.replace('"', " "))
        res = sp.search(q=q, type="album", limit=10, market=SPOTIFY_MARKET)
        album = album_pick(((res or {}).get("albums") or {}).get("items") or [], band, title)
        if not album:
            return "", []
        album_id = album["id"]
    items = (sp.album_tracks(album_id, limit=50, market=SPOTIFY_MARKET) or {}).get("items") or []
    return album_id, album_tracks_pick(items)


def block_sets(con):
    """(blocked artist keys, artist keys that still match) — for taken_by_block."""
    blocked = {nn for nn, o in get_overrides(con).items() if o["mode"] == "block"}
    live = (norm_set(kv_get(con, "taste") or []) | set(kv_get(con, "similar") or {})) - blocked
    return blocked, live


def taken_by_block(names, blocked, live):
    """ADR-0016: a Block override took this match away — one of its artists is blocked
    and none of the others still matches."""
    keys = {artist_key(n) for n in names}
    return bool(keys & blocked) and not keys & live


def discovery_artists(con, similar, days):
    """{artist key: name}: the Similar artist each Discovery concert of the next `days`
    days matched on, soonest first. Hidden matches don't count."""
    today = datetime.date.today()
    out = {}
    for (data,) in con.execute(
            "SELECT data FROM items WHERE kind='concert' AND match='discovery' AND hidden=0 "
            "AND date>=? AND date<=? ORDER BY date",
            (today.isoformat(), (today + datetime.timedelta(days=days)).isoformat())):
        hit = next((a for a in item_artists(json.loads(data)) if normalize(a) in similar), None)
        if hit:
            out.setdefault(artist_key(hit), hit)
    return out


def playlist_releases(con):
    """[(item id, band, album)]: the Releases for the playlist, newest first — out within
    the last PLAYLIST_DAYS days, neither hidden nor taken away by a block."""
    today = datetime.date.today()
    blocked, live = block_sets(con)
    out = []
    for iid, data in con.execute(
            "SELECT id, data FROM items WHERE kind='release' AND hidden=0 AND date>=? AND date<=? "
            "ORDER BY date DESC, ts DESC",
            ((today - datetime.timedelta(days=PLAYLIST_DAYS)).isoformat(), today.isoformat())):
        d = json.loads(data)
        bands = item_artists(d)
        if bands and d.get("album") and not taken_by_block(bands, blocked, live):
            out.append((iid, bands[0], d["album"]))
    return out


def playlist_write(sp, pid, uris, rename=False):
    """Replace the playlist's items; create the playlist first when there is none (any
    more). `rename` brings an older playlist's name and description up to date.
    Returns its id. Endpoints as of Spotify's February 2026 API."""
    details = {"name": PLAYLIST_NAME, "description": PLAYLIST_DESCRIPTION}
    if pid:
        try:
            if rename:
                sp._put(f"playlists/{pid}", payload=details)
            sp._put(f"playlists/{pid}/items", payload={"uris": uris})
            return pid
        except spotipy.SpotifyException as ex:
            if ex.http_status != 404:
                raise
    pl = sp._post("me/playlists", payload=dict(details, public=False))
    sp._put(f"playlists/{pl['id']}/items", payload={"uris": uris})
    return pl["id"]


def sync_spotify(con, taste, similar, untagged=frozenset()):
    """Never raises: Spotify trouble must not cost a scan. Reported in /api/status."""
    try:
        sp = _spotify()
    except SpotifyOauthError:
        return   # the taste refresh already nags for re-auth
    except Exception as ex:
        kv_set(con, "spotify_error", f"{type(ex).__name__}: {ex}")
        return
    try:
        _sync_spotify(con, sp, taste, similar, untagged)
        kv_set(con, "spotify_error", "")
    except Exception as ex:
        msg = f"{type(ex).__name__}: {ex}"
        log(f"spotify sync failed: {msg}")
        kv_set(con, "spotify_error", msg)


def _sync_spotify(con, sp, taste, similar, untagged):
    if CFG.releases_enabled:
        # ADR-0018: like the concerts, the Spotify release feed takes genre-proven artists
        # only — "untagged passes" rests on a Metal Archives listing, which Spotify isn't.
        spotify_releases(con, sp, [n for n in taste if normalize(n) not in untagged],
                         {nn: e for nn, e in similar.items() if nn not in untagged})
    # Artist ids: the app opens Discovery artists on Spotify
    targets = discovery_artists(con, similar, CFG.concert_lookahead)
    since = (datetime.date.today() - datetime.timedelta(days=30)).isoformat()
    for (data,) in con.execute("SELECT data FROM items WHERE kind='release' AND match='discovery' "
                               "AND date>=?", (since,)):
        for a in item_artists(json.loads(data)):
            if normalize(a) in similar:
                targets.setdefault(artist_key(a), a)
    cache = {nn: (sid, tracks, ts) for nn, sid, tracks, ts
             in con.execute("SELECT nn, id, tracks, ts FROM spotify")}
    looked = 0
    for nn, name in targets.items():
        sid, tracks, ts = cache.get(nn, ("", None, ""))
        if tracks is not None and _age_hours(ts) < SPOTIFY_TTL_DAYS * 24:
            continue
        if looked == SPOTIFY_LOOKUPS:
            break
        looked += 1
        aid, uris = spotify_lookup(sp, name, sid or "")
        con.execute("INSERT OR REPLACE INTO spotify(nn, id, tracks, ts) VALUES(?, ?, ?, ?)",
                    (nn, aid, json.dumps(uris), now_iso()))
    if looked:
        log(f"spotify: looked up {looked} discovery artists")

    # The Release playlist (ADR-0017)
    if not CFG.release_playlist:
        return
    state = kv_get(con, "playlist") or {}
    if PLAYLIST_SCOPE not in token_scopes():
        if not state.get("needs_auth"):
            log("spotify: the Release playlist needs a Spotify re-auth (python main.py auth)")
        kv_set(con, "playlist", dict(state, needs_auth=True))
        return
    releases = playlist_releases(con)
    albums = {iid: (tracks, ts) for iid, tracks, ts
              in con.execute("SELECT item, tracks, ts FROM spotify_albums")}
    looked = 0
    for iid, band, title in releases:
        tracks, ts = albums.get(iid, (None, ""))
        if tracks is not None and (tracks != "[]" or _age_hours(ts) < ALBUM_RETRY_HOURS):
            continue
        if looked == ALBUM_LOOKUPS:
            break
        looked += 1
        known = iid[len(SPOTIFY_ALBUM_URL):] if iid.startswith(SPOTIFY_ALBUM_URL) else ""
        album, uris = release_album(sp, band, title, known)
        con.execute("INSERT OR REPLACE INTO spotify_albums(item, album, tracks, ts) VALUES(?, ?, ?, ?)",
                    (iid, album, json.dumps(uris), now_iso()))
        albums[iid] = (json.dumps(uris), now_iso())
    if looked:
        log(f"spotify: looked up {looked} releases")
    per_release = [json.loads(albums[iid][0]) for iid, _, _ in releases
                   if iid in albums and albums[iid][0] not in (None, "[]")]
    uris = [u for t in per_release for u in t][:100]
    rename = state.get("source") != "releases"   # a playlist made for concerts (ADR-0015)
    if state.get("id") and not rename and state.get("uris") == uris and not state.get("needs_auth"):
        return
    if not state.get("id") and not uris:
        return   # no empty playlist in the user's library before there is anything to play
    pid = playlist_write(sp, state.get("id"), uris, rename=rename and bool(state.get("id")))
    kv_set(con, "playlist", {"id": pid, "url": f"https://open.spotify.com/playlist/{pid}",
                             "uris": uris, "releases": len(per_release), "source": "releases",
                             "ts": now_iso(), "needs_auth": False})
    log(f"spotify: Release playlist now {len(uris)} tracks from {len(per_release)} releases")


# ------------------------------------------------------------ spotify release feed
# ADR-0018. Metal Archives lists metal only; the rock half of the taste set never had a
# release feed. Spotify has every band's albums and singles: each cycle checks a slice of
# the artists with a known Spotify id, oldest check first, so the whole set comes round
# every few days. Favorite artists are checked at least daily; on Fridays, when nearly
# everything comes out, Favorite and active artists go first (ADR-0019).
FEED_CHECKS = 100        # artists per cycle (two requests each)
FEED_FAVORITE_HOURS = 20
FEED_NEW_DAYS = 14       # older Releases are listed but not announced (> a full round)
FEED_PAUSE = 0.2         # seconds between requests: Spotify's rate limit is undisclosed
FEED_ACTIVE_DAYS = 365   # an artist with a release this recent counts as active


def artist_releases(sp, aid):
    """The artist's newest albums and singles/EPs (five of each; Spotify returns each
    group newest first)."""
    out = []
    for group in ("album", "single"):
        time.sleep(FEED_PAUSE)
        res = sp._get(f"artists/{aid}/albums", include_groups=group, market=SPOTIFY_MARKET, limit=5)
        out += [a for a in (res or {}).get("items") or [] if a]
    return out


def spotify_release(album, band):
    """A Spotify album as a Release (the shape `parse_row` gives Metal Archives rows), or
    None without a day-exact release date."""
    if album.get("release_date_precision") != "day" or not album.get("id") or not album.get("name"):
        return None
    names = [a["name"] for a in album.get("artists") or [] if a.get("name")]
    bands = names if any(same_artist(n, band) for n in names) else [band] + names
    kind = album.get("album_type")
    tracks = album.get("total_tracks") or 0
    return {"band": " / ".join(bands), "bands": bands, "album": album["name"],
            "url": SPOTIFY_ALBUM_URL + album["id"],
            "type": "Full-length" if kind == "album" else ("EP" if tracks >= 4 else "Single"),
            "genre": "", "date": album.get("release_date") or ""}


def feed_due(rows, favorites, limit, now=None):
    """Artist keys to check this cycle from [(key, checked ts or None, latest release
    date or None)]. Usually: Favorite artists not checked for FEED_FAVORITE_HOURS, then
    the longest-unchecked. On a Friday (UTC), the day Spotify releases come out: first
    the Favorite artists, then the active ones (latest release first), each only if not
    checked yet that day; then as usual."""
    now = now or datetime.datetime.now(datetime.timezone.utc)
    today = now.date().isoformat()
    active_since = (now.date() - datetime.timedelta(days=FEED_ACTIVE_DAYS)).isoformat()

    def age(ts):
        return (now - datetime.datetime.fromisoformat(ts)).total_seconds() / 3600 if ts else 1e9

    def day_no(date):
        try:
            return datetime.date.fromisoformat(date or "").toordinal()
        except ValueError:
            return 0

    def rank(row):
        nn, ts, latest = row
        if now.weekday() == 4 and (ts or "")[:10] != today:
            if nn in favorites:
                return (0, -age(ts), nn)
            if (latest or "") >= active_since and day_no(latest):
                return (1, -day_no(latest), nn)   # the latest release first
        if nn in favorites and age(ts) >= FEED_FAVORITE_HOURS:
            return (0, -age(ts), nn)
        return (2, -age(ts), nn)

    return [row[0] for row in sorted(rows, key=rank)[:limit]]


def spotify_releases(con, sp, taste, similar):
    """Record and announce the Releases Spotify has for the due artists. An artist's first
    check only records (seeding, as every feed does), as does a Release older than
    FEED_NEW_DAYS. Releases already in from Metal Archives are skipped."""
    names = {normalize(n): n for n in taste}
    known_keys = set(names)
    names.update((nn, e["name"]) for nn, e in similar.items() if nn not in names)
    ids = {nn: (sid, checked, latest) for nn, sid, checked, latest in con.execute(
        "SELECT nn, id, checked, latest FROM spotify WHERE id IS NOT NULL AND id != ''") if nn in names}
    favorites = norm_set(kv_get(con, "favorites") or [])
    due = feed_due([(nn, c, lt) for nn, (_, c, lt) in ids.items()], favorites, FEED_CHECKS)
    today = datetime.date.today()
    oldest = (today - datetime.timedelta(days=BACKFILL_DAYS)).isoformat()
    fresh = (today - datetime.timedelta(days=FEED_NEW_DAYS)).isoformat()
    have = release_keys(con)
    new_known, new_disc, listed = [], [], 0
    for nn in due:
        sid, checked, _ = ids[nn]
        try:
            albums = artist_releases(sp, sid)
        except spotipy.SpotifyException as ex:
            if ex.http_status not in (400, 404):
                raise
            albums = []   # a stale id: nothing to find, check again next round
        for album in albums:
            x = spotify_release(album, names[nn])
            if not x or not oldest <= x["date"] <= today.isoformat() or seen_has(con, x["url"]):
                continue
            if any(release_key(b, x["album"]) in have for b in x["bands"]):
                continue   # Metal Archives (or another artist's check) has it already
            have.update((release_key(b, x["album"]), x["url"]) for b in x["bands"])
            kind = "known" if nn in known_keys else "discovery"
            if kind == "discovery":
                x["sources"] = similar[nn]["sources"]
            record_item(con, "release", kind, x, False)
            if checked is None or x["date"] < fresh:
                mark_seen(con, x["url"])
                listed += 1
            else:
                (new_known if kind == "known" else new_disc).append(x)
        # "2024" and "2024-05" (no exact day) count as that year's/month's first day
        latest = max(((a.get("release_date") or "") + "-01-01")[:10] for a in albums) if albums else None
        con.execute("UPDATE spotify SET checked=?, latest=COALESCE(?, latest) WHERE nn=?",
                    (now_iso(), latest, nn))
    quiet = announce_releases(con, new_known, new_disc)
    if due:
        log(f"spotify releases: checked {len(due)} of {len(ids)} artists -> "
            f"{len(new_known)} new known, {len(new_disc)} new discovery"
            + (f" ({quiet} listed without a notification)" if quiet else "")
            + (f", {listed} older listed silently" if listed else ""))


# --------------------------------------------------------------------- cycle
def _nag_reauth(con):
    # review #7: fire the re-auth nag once, not every 6h. Cleared on the next
    # successful refresh.
    if kv_get(con, "reauth_nagged"):
        return
    notify("Spotify re-auth needed",
           "Run:  docker compose run --rm notifier auth\n"
           "then restart. (Spotify refresh tokens expire ~every 6 months.)",
           tags=["warning", "key"])
    kv_set(con, "reauth_nagged", True)


def refresh_taste_if_stale(con):
    ts = kv_get(con, "taste_ts")
    # taste_sig: a changed gate or similarity setting invalidates the cached sets right
    # away instead of serving the old ones for up to TASTE_TTL_HOURS. The API clears
    # taste_ts for the same effect when an override changes.
    if (ts and _age_hours(ts) < CFG.ttl and kv_get(con, "taste") is not None
            and kv_get(con, "taste_sig") == CFG.taste_sig):
        return kv_get(con, "taste"), kv_get(con, "similar")
    sig = CFG.taste_sig  # as of now: a setting changed mid-refresh must trigger another one
    cached_taste, cached_similar = kv_get(con, "taste"), kv_get(con, "similar") or {}
    try:
        log("refreshing taste: fetching Spotify library")
        sp = _spotify()
        spotify = fetch_taste(sp)   # {name: spotify id}
        favorites = fetch_favorites(sp)
        overrides = get_overrides(con)
        # An "allow" override on a band Spotify doesn't know makes it a followed band.
        have = {artist_key(n) for n in spotify}
        names = sorted(list(spotify) + [o["name"] for k, o in overrides.items()
                                  if o["mode"] == "allow" and k not in have])
        ids = {n: (sid, "") for n, sid in spotify.items()}
        log(f"taste: {len(names)} artists; genre-gating via MusicBrainz tags "
            f"(cached {CFG.genre_tags_ttl_days:.0f}+ days)")
        taste_v = genre_gate(con, names, "taste", overrides, ids)
        taste = sorted(n for n, v in taste_v.items() if v != "drop")
        log(f"taste: {len(taste)} artists; querying ListenBrainz similar "
            f"(cached {CFG.similar_ttl_days:.0f}+ days)")
        cand = high_confidence(fetch_similar(con, taste, ids), norm_set(taste))
        # Similar artists of a rock band are not all rock; gate them the same way.
        similar_v = genre_gate(con, [e["name"] for e in cand.values()], "similar", overrides,
                               {e["name"]: ("", e.get("mbid", "")) for e in cand.values()})
        similar = {nn: e for nn, e in cand.items() if similar_v[e["name"]] != "drop"}
    except SpotifyOauthError:
        _nag_reauth(con)
        log("spotify token missing or expired; continuing on cached taste")
        return cached_taste or [], cached_similar
    except Exception as ex:
        # review #5: a transient Spotify/MusicBrainz failure shouldn't black out the MA
        # scan for a whole cycle — fall back to cached taste when we have it. But say so:
        # a source that stays down (SourceDown, ADR-0013) must not go unnoticed for weeks.
        if cached_taste is not None:
            msg = f"{type(ex).__name__}: {ex}"
            log(f"taste refresh failed ({msg}); using cached taste")
            if kv_get(con, "taste_error") != msg:
                notify("Taste refresh failed", msg[:300], tags=["warning"])
                kv_set(con, "taste_error", msg)
            return cached_taste, cached_similar
        log(f"taste refresh failed ({type(ex).__name__}: {ex}); no cached taste — aborting cycle")
        raise
    untagged = [n for n, v in list(taste_v.items()) + list(similar_v.items()) if v == "untagged"]
    # The artists table is the app's view of the gate: every artist with its verdict,
    # the dropped ones included (that is where you go to un-drop one). Taste rows first —
    # a dropped taste artist can come back as a similar candidate under the same key.
    rows = [(artist_key(n), n, "taste", v, "[]") for n, v in taste_v.items()]
    rows += [(nn, e["name"], "similar", similar_v[e["name"]], json.dumps(e["sources"]))
             for nn, e in cand.items()]
    con.execute("BEGIN")
    try:
        kv_set(con, "taste", taste)
        kv_set(con, "similar", similar)
        kv_set(con, "favorites", sorted(favorites))
        # Spotify's own ids beat a search by name (ADR-0015); a changed id drops the tracks.
        con.executemany("INSERT INTO spotify(nn, id, tracks, ts) VALUES(?, ?, NULL, ?) "
                        "ON CONFLICT(nn) DO UPDATE SET id=excluded.id, tracks=NULL "
                        "WHERE spotify.id IS NOT excluded.id",
                        [(artist_key(n), sid, now_iso())
                         for n, sid in list(spotify.items()) + list(favorites.items()) if sid])
        kv_set(con, "untagged", sorted(norm_set(untagged)))
        kv_set(con, "taste_sig", sig)
        kv_set(con, "taste_ts", now_iso())
        kv_set(con, "reauth_nagged", False)
        kv_set(con, "taste_error", "")
        con.execute("DELETE FROM artists")
        con.executemany("INSERT OR IGNORE INTO artists(nn, name, role, verdict, sources) "
                        "VALUES(?, ?, ?, ?, ?)", rows)
        con.execute("COMMIT")
    except Exception:
        con.execute("ROLLBACK")
        raise
    log(f"taste refreshed: {len(taste)} artists ({len(favorites)} favorites) -> "
        f"{len(similar)} high-confidence similar")
    return taste, similar


def run_concerts(con, taste_norm, similar):
    # Opt-in supplement to the release scan (ADR-0008). Self-contained: never raises,
    # so a flaky reverse-engineered API can't abort the (already-notified) release cycle
    # or leave release `seen` marks uncommitted. Failures alert once, deduped like the
    # main error path. Runs only when CONCERT_CITIES is set.
    if not CFG.concert_cities:
        return
    if not taste_norm and kv_get(con, "concerts_initialized") is None:
        # Same trap as review #8 on the release side: seeding on an empty taste (auth not
        # done yet) marks nothing, then the whole lookahead window floods as "new" once
        # auth works. The release seed guard used to cover this by aborting the cycle
        # first; in concerts-only mode (ADR-0009) there is no release seed to hide behind.
        log("first concert run but taste is empty (auth not done?) — not seeding yet")
        return
    try:
        events = scan_concerts()
    except Exception as ex:
        msg = f"{type(ex).__name__}: {ex}"
        log(f"concert scan failed: {msg}")
        if kv_get(con, "concert_last_error") != msg:
            notify("Concert scan error", msg[:300], tags=["warning"])
            kv_set(con, "concert_last_error", msg)
        return
    kv_set(con, "concert_last_error", "")
    known, disc = match_concerts(events, taste_norm, similar)
    new_known = [e for e in known if not seen_has(con, e["id"])]
    new_disc = [e for e in disc if not seen_has(con, e["id"])]
    for kind, evs in (("known", known), ("discovery", disc)):
        for e in evs:
            record_item(con, "concert", kind, e, False)

    # A city added later (from the app) must not dump its whole lookahead window as "new":
    # shows in a city we have not seeded yet are marked seen silently, like a first run.
    cities = sorted(norm_set(CFG.concert_cities))
    seeded = kv_get(con, "concert_cities_seeded")
    if kv_get(con, "concerts_initialized") is not None and seeded is not None and set(cities) - set(seeded):
        fresh = [e for e in new_known + new_disc if normalize(e["city"]) not in seeded]
        for e in fresh:
            mark_seen(con, e["id"])
        new_known = [e for e in new_known if e not in fresh]
        new_disc = [e for e in new_disc if e not in fresh]
        log(f"concerts: new cities {sorted(set(cities) - set(seeded))} — seeded {len(fresh)} shows silently")
    kv_set(con, "concert_cities_seeded", cities)

    if kv_get(con, "concerts_initialized") is None:
        # Separate seed gate from the release `initialized` flag: enabling concerts on an
        # existing install must seed silently once, not flood the whole lookback window.
        for e in known + disc:
            mark_seen(con, e["id"])
        kv_set(con, "concerts_initialized", True)
        notify("Concert tracking on",
               f"Watching {len(CFG.concert_cities)} cities "
               f"({', '.join(CFG.concert_cities[:6])}). "
               f"Seeded {len(new_known) + len(new_disc)} current shows; "
               f"you'll be pinged on new ones from here on.", tags=["stadium"])
        log(f"concerts: seeded {len(new_known) + len(new_disc)} shows (no spam)")
    else:
        quiet = _announce(con, "concert", [
            ("known", e, e["acts"], _concert_title(e), _concert_body(e), ["stadium"]) for e in new_known
        ] + [
            ("discovery", e, e["acts"], _concert_title(e),
             _concert_body(e) + f"\n🔍 similar to {', '.join(e['sources'][:4])}", ["stadium", "mag"])
            for e in new_disc])
        log(f"concerts: {len(events)} shows -> {len(new_known)} new known, "
            f"{len(new_disc)} new discovery" + (f" ({quiet} listed without a notification)" if quiet else ""))


def run_releases(con, taste, taste_norm, similar):
    """The Metal Archives half of a cycle. Returns False if the cycle should abort
    (first run with an empty taste — see below), True otherwise."""
    releases = scan_releases()
    namesake = Namesakes(con)
    known, disc = match(releases, taste_norm, similar, namesake)
    known, disc = drop_duplicates(con, known), drop_duplicates(con, disc)

    new_known = [r for r in known if not seen_has(con, r["url"])]
    new_disc = [r for r in disc if not seen_has(con, r["url"])]
    if taste:  # same guard as the seed below: nothing to remember before auth works
        for kind, rels in (("known", known), ("discovery", disc)):
            for r in rels:
                record_item(con, "release", kind, r, False)

    if kv_get(con, "initialized") is None:
        # review #8: don't seed on an empty taste (e.g. first run with broken auth),
        # or the whole lookback window floods as "new" once auth is fixed.
        if not taste:
            log("first run but taste is empty (auth not done?) — not seeding yet")
            return False
        for r in known + disc:
            mark_seen(con, r["url"])
        kv_set(con, "initialized", True)
        notify("Metal notifier started",
               f"Tracking {len(taste)} artists (+{len(similar)} similar acts). "
               f"Seeded {len(new_known) + len(new_disc)} current releases; "
               f"you'll be pinged on new ones from here on.", tags=["guitar"])
        log(f"first run: seeded {len(new_known) + len(new_disc)} releases (no spam)")
    else:
        quiet = announce_releases(con, new_known, new_disc)
        log(f"scan: {len(releases)} releases -> {len(new_known)} new known, "
            f"{len(new_disc)} new discovery" + (f" ({quiet} listed without a notification)" if quiet else ""))
        backfill_releases(con, taste_norm, similar, namesake)
        attach_band_urls(con)
        prune_namesakes(con, taste_norm, similar, namesake)
        if namesake.looked:
            log(f"namesakes: {namesake.looked} MusicBrainz lookups"
                + (" (MusicBrainz down, the rest waits)" if namesake.down else ""))
    return True


def announce_releases(con, new_known, new_disc):
    """Announce new Release matches of either source; returns how many stayed quiet."""
    return _announce(con, "release", [
        ("known", r, r.get("bands") or [r["band"]], f"{r['band']} – {r['album']}", _meta(r), ["guitar"])
        for r in new_known
    ] + [
        ("discovery", r, r.get("bands") or [r["band"]], f"{r['band']} – {r['album']}",
         _meta(r) + f"\n🔍 similar to {', '.join(r['sources'][:4])}", ["mag"])
        for r in new_disc])


BACKFILL_DAYS = 90   # = PLAYLIST_DAYS: what the Release playlist can use


def backfill_releases(con, taste_norm, similar, namesake=None):
    """ADR-0018: once, the Metal Archives Releases of the last BACKFILL_DAYS days before
    the scan window, recorded silently — they fill the Match list and the Release
    playlist but are old news. Retried next cycle if Metal Archives fails."""
    if kv_get(con, "releases_backfilled"):
        return
    today = datetime.date.today()
    try:
        rels = scan_releases((today - datetime.timedelta(days=BACKFILL_DAYS)).isoformat(),
                             (today - datetime.timedelta(days=CFG.lookback + 1)).isoformat())
    except Exception as ex:
        log(f"backfill: Metal Archives failed ({type(ex).__name__}: {ex}); retrying next cycle")
        return
    known, disc = match(rels, taste_norm, similar, namesake)
    known, disc = drop_duplicates(con, known), drop_duplicates(con, disc)
    for kind, rs in (("known", known), ("discovery", disc)):
        for r in rs:
            record_item(con, "release", kind, r, False)
            mark_seen(con, r["url"])
    kv_set(con, "releases_backfilled", True)
    log(f"backfill: {len(rels)} releases of the last {BACKFILL_DAYS} days -> "
        f"{len(known)} known, {len(disc)} discovery (listed, not announced)")


def cycle(con):
    log("cycle start")
    CFG.apply(kv_get(con, "settings"))   # ADR-0011: settings saved from the app
    taste, similar = refresh_taste_if_stale(con)
    if kv_get(con, "favorites") is None:
        # ADR-0014 on an install with a fresh taste cache: three calls now rather than
        # no Favorite artists until the next refresh.
        try:
            kv_set(con, "favorites", sorted(fetch_favorites(_spotify())))
        except Exception as ex:
            log(f"favorites: Spotify top artists failed ({type(ex).__name__}: {ex})")
    # A "block" override takes effect here, at match time, so it works immediately and
    # without waiting for (or forcing) a taste refresh.
    blocked = {k for k, o in get_overrides(con).items() if o["mode"] == "block"}
    taste = [n for n in taste if artist_key(n) not in blocked]
    similar = {nn: e for nn, e in similar.items() if nn not in blocked}
    taste_norm = norm_set(taste)

    if CFG.releases_enabled:
        if not run_releases(con, taste, taste_norm, similar):
            return
    elif CFG.concert_cities:
        # ADR-0009: concerts-only. Metal Archives is never touched; the `initialized`
        # seed gate stays unset, so flipping releases back on seeds silently once
        # instead of flooding the window.
        log("releases disabled (RELEASES_ENABLED=false) — concerts only")
    else:
        log("releases disabled and no concert cities set — nothing to scan")

    # ADR-0010: untagged artists passed the gate only on the strength of "a Metal Archives
    # hit proves the genre". Eventim proves nothing, so concerts match tagged artists only.
    untagged = set(kv_get(con, "untagged") or [])
    run_concerts(con, taste_norm - untagged,
                 {nn: e for nn, e in similar.items() if nn not in untagged})
    # ADR-0015: after the concerts, so a new Discovery concert makes it in this cycle.
    sync_spotify(con, taste, similar, untagged)

    kv_set(con, "last_error", "")
    kv_set(con, "last_cycle_ts", now_iso())


# Shared with the companion API (ADR-0011): WAKE cuts the sleep between cycles short
# ("scan now", or a setting changed); STATE is what /api/status reports.
WAKE = threading.Event()
STATE = {"running": False, "next_scan": None}


def run_loop():
    con = db()
    CFG.apply(kv_get(con, "settings"))
    if CFG.api_token:
        import api
        api.start(sys.modules[__name__])
        log(f"companion API listening on :{CFG.api_port}")
    else:
        log("API_TOKEN not set — companion API disabled")
    while True:
        STATE["running"] = True
        try:
            cycle(con)
        except Exception as ex:
            msg = f"{type(ex).__name__}: {ex}"
            log(f"cycle error: {msg}")
            if kv_get(con, "last_error") != msg:  # don't spam repeats
                notify("Metal notifier error", msg[:300], tags=["warning"])
                kv_set(con, "last_error", msg)
        finally:
            STATE["running"] = False
        wait = CFG.scan_interval * 3600
        STATE["next_scan"] = (datetime.datetime.now(datetime.timezone.utc)
                              + datetime.timedelta(seconds=wait)).isoformat()
        # A wake-up that arrived mid-cycle is still set, so the next cycle starts at once
        # and picks up whatever changed while this one was running.
        WAKE.wait(wait)
        WAKE.clear()


def require_env():
    missing = [k for k, v in {
        "SPOTIFY_CLIENT_ID": CFG.spotify_id, "SPOTIFY_CLIENT_SECRET": CFG.spotify_secret}.items() if not v]
    # ADR-0012: one notification channel is required — ntfy, or the companion app (which
    # needs the API). Both is fine.
    if not CFG.ntfy_topic and not CFG.api_token:
        missing.append("NTFY_TOPIC (or API_TOKEN, to be notified by the companion app)")
    if missing:
        sys.exit("Missing required env: " + ", ".join(missing) + " (see .env.example)")
    # With the API on, both feeds may be off for now — the app can switch one on later.
    if not CFG.releases_enabled and not CFG.concert_cities and not CFG.api_token:
        sys.exit("RELEASES_ENABLED=false and CONCERT_CITIES is empty — nothing to notify "
                 "about. Set CONCERT_CITIES (see .env.example) or re-enable releases.")


# ------------------------------------------------------------------ selftest
def inherited_verdicts(con, names, min_votes=3, share=0.8):
    """Preview for an idea not yet decided: an untagged artist takes the genre of its
    ListenBrainz similar artists. {name: (verdict, rock votes, other votes, rock examples)}
    from the caches only (no network); verdict "rock" when >= min_votes of the tagged
    similar artists are rock/metal and they make up >= share of them, "other" when the
    others do, "unknown" otherwise (no mbid, no cached list, too few tagged)."""
    out = {}
    for name in names:
        row = con.execute("SELECT mbid FROM mb WHERE nn=?", (artist_key(name),)).fetchone()
        sim = row and row[0] and con.execute("SELECT data FROM lb_similar WHERE mbid=?", (row[0],)).fetchone()
        rock, other = [], 0
        for sname, _, _ in (json.loads(sim[0])[:CFG.similar_limit] if sim else []):
            t = con.execute("SELECT tags FROM mb WHERE nn=?", (artist_key(sname),)).fetchone()
            v = genre_verdict([tuple(x) for x in json.loads(t[0])]) if t else None
            if v:
                rock.append(sname)
            elif v is False:
                other += 1
        n = len(rock) + other
        verdict = ("rock" if len(rock) >= min_votes and len(rock) >= share * n else
                   "other" if other >= min_votes and other >= share * n else "unknown")
        out[name] = (verdict, len(rock), other, rock[:3])
    return out


def selftest():
    assert normalize("The Ökämp Band!") == "okampband", normalize("The Ökämp Band!")
    assert normalize("Mötley Crüe") == "motleycrue"
    assert norm_set(["Аркона", "Metallica", "The Who"]) == {"metallica", "who"}  # #2

    # ADR-0009: only an explicit falsey word turns releases off; unset stays on.
    assert _env_bool("true") and _env_bool("1") and _env_bool("anything")
    assert not any(_env_bool(v) for v in ("false", "False", " FALSE ", "0", "no", "off", ""))

    row = ['<a href="https://x/bands/Metallica/125">Metallica</a>',
           '<a href="https://x/albums/Metallica/72_Seasons/1052540">72 Seasons</a>',
           'Full-length', 'Thrash Metal', 'April 14th, 2023']
    p = parse_row(row)
    assert p["band"] == "Metallica" and p["bands"] == ["Metallica"] and p["album"] == "72 Seasons"
    assert p["url"].endswith("/1052540") and p["type"] == "Full-length"

    split = ['<a href="/b/A/1">Aaa</a> / <a href="/b/B/2">Bbb</a>',  # #6 split: two bands
             '<a href="/albums/split/9">Split LP</a>', 'Split', 'Black Metal', '2020']
    sp = parse_row(split)
    assert sp["bands"] == ["Aaa", "Bbb"] and sp["band"] == "Aaa / Bbb", sp
    assert p["band_urls"] == ["https://x/bands/Metallica/125"] and sp["band_urls"] == ["/b/A/1", "/b/B/2"]

    # ADR-0020: namesakes. MusicBrainz links Witchcraft (SE) to MA band 111 only.
    assert ma_band_id("https://www.metal-archives.com/bands/Witchcraft/111") == "111"
    assert ma_band_id("https://www.metal-archives.com/band.php?id=42") == "42"
    assert ma_band_id("https://www.metal-archives.com/albums/x/y/5") == ""
    c = db(":memory:")
    c.executemany("INSERT INTO mb(nn, mbid, tags, ts) VALUES(?, ?, '[]', ?)",
                  [("witchcraft", "mb-wc", now_iso()), ("invain", "mb-iv", now_iso()), ("glyph", "", now_iso())])
    looked = []
    real = {k: globals()[k] for k in ("mb_ma_links",)}
    globals()["mb_ma_links"] = lambda mbid: looked.append(mbid) or {"mb-wc": ["111"], "mb-iv": []}[mbid]
    try:
        ns = Namesakes(c, budget=5)
        ma = "https://www.metal-archives.com/bands/"
        assert ns("witchcraft", ma + "Witchcraft/999")              # another Witchcraft
        assert not ns("witchcraft", ma + "Witchcraft/111")          # ours
        assert not ns("invain", ma + "In_Vain/5")                   # MusicBrainz has no MA link: can't tell
        assert not ns("glyph", ma + "Glyph/7")                      # no mbid: can't tell
        assert not ns("witchcraft", "")                             # no band page: can't tell
        assert looked == ["mb-wc", "mb-iv"], looked                 # each looked up once, then cached
        assert not Namesakes(c, budget=0)("unknown", ma + "X/1")
        taste, sim = {"witchcraft"}, {"invain": {"sources": ["Opeth"]}}
        wrong = {"bands": ["Witchcraft"], "band_urls": [ma + "Witchcraft/999"]}
        right = {"bands": ["Witchcraft"], "band_urls": [ma + "Witchcraft/111"]}
        split = {"bands": ["Witchcraft", "In Vain"], "band_urls": [ma + "Witchcraft/999", ma + "In_Vain/5"]}
        assert match([wrong, right], taste, sim, ns) == ([right], [])
        k, d = match([split], taste, sim, ns)                       # the split still matches on In Vain
        assert k == [] and len(d) == 1 and d[0]["sources"] == ["Opeth"]
        assert match([wrong], taste, sim) == ([wrong], [])          # without the check: by name
        for i, r in enumerate((wrong, right)):
            record_item(c, "release", "known", dict(r, url=f"https://www.metal-archives.com/albums/w/a/{i}",
                                                    band="Witchcraft", album=f"A{i}"), False)
        prune_namesakes(c, taste, sim, ns)
        assert [r[0] for r in c.execute("SELECT id FROM items")] == ["https://www.metal-archives.com/albums/w/a/1"]
    finally:
        globals().update(real)

    cand = {
        "a": {"name": "A", "sources": {"x"}, "score": 0.7},           # strong score -> in
        "b": {"name": "B", "sources": {"x"}, "score": 0.3},           # 1 src, weak score -> out
        "c": {"name": "C", "sources": {"x", "y"}, "score": 0.4},      # consensus + >=floor -> in
        "d": {"name": "D", "sources": {"x", "y"}, "score": 0.1},      # consensus but < floor -> out (old OR let this in)
        "known": {"name": "K", "sources": {"x", "y"}, "score": 0.9},  # already taste -> out
    }
    hc = high_confidence(cand, {"known"})
    assert set(hc) == {"a", "c"}, set(hc)
    assert hc["c"]["sources"] == ["x", "y"]

    # --- genre gate (ADR-0010) ---
    gv = genre_verdict
    assert gv([("thrash metal", 100), ("metal", 80), ("seen live", 40)]) is True
    assert gv([("classic rock", 100), ("rock", 90), ("pop", 60)]) is True      # rock outweighs pop
    assert gv([("pop", 100), ("female vocalists", 70), ("pop rock", 45)]) is False  # pop outweighs
    assert gv([("hip-hop", 100), ("rap", 90), ("rap metal", 10)]) is False     # stray tag < min weight
    assert gv([("pop punk", 100), ("pop", 60)]) is True                        # allow beats "pop" inside the tag
    assert gv([("hardcore", 100), ("gabber", 80), ("techno", 60)]) is False    # bare hardcore != punk
    assert gv([("synthwave", 100), ("cyberpunk", 90)]) is False                # look-alike, not punk
    assert gv([("indie", 100), ("seen live", 50)]) is False                    # tagged, but nothing allowed
    assert gv([]) is None                                                      # untagged -> unknown

    # --- app settings + feed helpers (ADR-0011) ---
    assert coerce_setting("genre_allow", [" Rock ", "metal", "rock"]) == ["rock", "metal"]
    assert coerce_setting("concert_cities", ["Köln", " Essen "]) == ["Köln", "Essen"]  # case kept
    assert coerce_setting("score_min", 1) == 1.0 and coerce_setting("consensus", 3) == 3
    for bad in (("score_min", 1.5), ("consensus", 2.5), ("genre_filter", "yes"),
                ("genre_allow", []), ("concert_cities", "Köln"), ("nope", 1), ("lead_days", True)):
        try:
            coerce_setting(*bad)
            raise AssertionError(f"accepted {bad}")
        except ValueError:
            pass
    c = Cfg()
    c.apply({"genre_min_weight": 55, "consensus": "junk"})                  # junk -> default kept
    assert c.genre_min_weight == 55 and c.consensus == c._defaults["consensus"]
    sig = c.taste_sig
    c.apply({})
    assert c.genre_min_weight == c._defaults["genre_min_weight"] and c.taste_sig != sig
    assert ma_date_iso("April 14th, 2023") == "2023-04-14" and ma_date_iso("December 1st, 2026") == "2026-12-01"
    assert ma_date_iso("2023") == "" and ma_date_iso("") == ""
    assert artist_key("Mötley Crüe") == "motleycrue" and artist_key(" Аркона ") == "аркона"

    taste_norm = {"metallica"}
    similar = {"slayer": {"name": "Slayer", "sources": ["Metallica"]}}
    rels = [{"bands": ["Metallica"], "album": "x", "url": "1"},
            {"bands": ["Slayer"], "album": "y", "url": "2"},
            {"bands": ["Nobody"], "album": "z", "url": "3"},
            {"bands": ["Foo", "Metallica"], "album": "split", "url": "4"},  # #6 2nd band known
            {"bands": ["Аркона"], "album": "cyr", "url": "5"}]              # #2 empty norm, no match
    known, disc = match(rels, taste_norm, similar)
    assert [r["url"] for r in known] == ["1", "4"], [r["url"] for r in known]
    assert [r["url"] for r in disc] == ["2"] and disc[0]["sources"] == ["Metallica"]

    # --- concerts (ADR-0008) ---
    prod = {"productId": 20949496, "name": "72 Seasons Tour",
            "attractions": [{"name": "Metallica"}, {"name": "Pantera"}],
            "link": "https://www.eventim.de/event/x-20949496/",
            "typeAttributes": {"liveEntertainment": {
                "startDate": "2026-08-01T20:00:00+02:00",
                "location": {"city": "Dortmund", "name": "Westfalenhallen"}}}}
    ev = parse_event(prod)
    assert ev["id"] == "eventim:2026-08-01|dortmund|metallica", ev["id"]
    assert ev["acts"] == ["Metallica", "Pantera"]
    assert ev["city"] == "Dortmund" and ev["venue"] == "Westfalenhallen" and ev["date"] == "2026-08-01"
    assert ev["start"] == "2026-08-01T20:00:00+02:00"
    midnight = {"productId": 1, "link": "x", "attractions": [{"name": "A"}], "typeAttributes": {
        "liveEntertainment": {"startDate": "2026-08-01T00:00:00+02:00", "location": {}}}}
    assert parse_event(midnight)["start"] == "", "midnight means Eventim has no time"
    sc = db(":memory:")
    record_item(sc, "concert", "known", dict(ev, start=""), False)      # recorded before starts were kept
    record_item(sc, "concert", "known", ev, False)
    assert json.loads(sc.execute("SELECT data FROM items").fetchone()[0])["start"] == ev["start"]
    record_item(sc, "concert", "known", dict(ev, start="2026-08-01T19:00:00+02:00"), False)   # moved
    assert json.loads(sc.execute("SELECT data FROM items").fetchone()[0])["start"].startswith("2026-08-01T19")
    assert parse_event({"name": "no id"}) is None          # missing productId/link -> dropped
    assert _concert_title(ev) == "Metallica live in Dortmund"
    # Same show sold as two ticket products (different productId, different lineup depth)
    # must collapse to ONE id, so one gig can't fire multiple pushes.
    variant = dict(prod, productId=99999999, attractions=[{"name": "Metallica"}])
    assert parse_event(variant)["id"] == ev["id"], "ticket-product variants must share an id"

    events = [
        {"id": "a", "acts": ["Metallica"], "city": "X"},                  # known
        {"id": "b", "acts": ["Slayer"], "city": "Y"},                     # discovery
        {"id": "c", "acts": ["Nobody"], "city": "Z"},                     # no match
        {"id": "d", "acts": ["SaD - Metallica Tribute"], "city": "W"},    # tribute -> no false match
        {"id": "e", "acts": ["Foo", "Metallica"], "city": "V"}]           # 2nd act known
    ck, cd = match_concerts(events, taste_norm, similar)
    assert [e["id"] for e in ck] == ["a", "e"], [e["id"] for e in ck]
    assert [e["id"] for e in cd] == ["b"] and cd[0]["sources"] == ["Metallica"]

    # --- MusicBrainz + ListenBrainz (ADR-0013) ---
    scaled = _scale_tags([("heavy metal", 16), ("hard rock", 11), ("pop rock", "2"),
                          ("sucks", -1), ("metal", 0), (None, 5), ("odd", "junk")])
    assert scaled == [("heavy metal", 100), ("hard rock", 69), ("pop rock", 12)], scaled
    assert _scale_tags([("x", -2)]) == [] and _scale_tags([]) == []
    assert genre_verdict(scaled) is True
    ghost = {"id": "swe", "name": "Ghost", "score": 100,
             "tags": [{"name": "heavy metal", "count": 16}, {"name": "hard rock", "count": 11}]}
    jp ={"id": "jp", "name": "Ghost", "score": 100, "tags": [{"name": "psychedelic rock", "count": 2}]}
    near = {"id": "near", "name": "Ghost Bath", "score": 90, "tags": [{"name": "black metal", "count": 40}]}
    assert mb_pick("Ghost", [jp, near, ghost])["id"] == "swe"     # best-tagged namesake wins
    assert mb_pick("Ghost", [near]) is None                        # near-miss lends no tags
    hosen = {"id": "dth", "name": "Die Toten Hosen", "aliases": [{"name": "Tote Hosen"}]}
    assert mb_pick("Tote Hosen", [hosen])["id"] == "dth"          # alias counts as the name
    assert mb_pick("The Ghost", [ghost])["id"] == "swe"           # same artist_key
    assert _mb_phrase('Say "Hi" \\o/') == '"Say \\"Hi\\" \\\\o/"'

    lb = lb_scale([{"artist_mbid": "b", "name": "B", "score": 100},
                   {"artist_mbid": "a", "name": "A", "score": 400},
                   {"artist_mbid": "", "name": "no id", "score": 999},
                   {"artist_mbid": "c", "name": "C", "score": "junk"}, "junk"])
    assert lb == [("A", "a", 1.0), ("B", "b", 0.25)], lb
    assert lb_scale([]) == [] and lb_scale(None) == []
    assert lb_scale([{"artist_mbid": "z", "name": "Z", "score": 0}]) == []

    br = _Breaker("X")
    for _ in range(_Breaker.LIMIT - 1):
        br.fail(ValueError("boom"))
    br.ok()                                    # one success resets the run
    br.fail(ValueError("boom"))
    try:
        for _ in range(_Breaker.LIMIT):
            br.fail(ValueError("boom"))
        raise AssertionError("breaker never tripped")
    except SourceDown as ex:
        assert "X: 25 requests in a row failed" in str(ex) and br.failed == 2 * _Breaker.LIMIT - 1

    # Wire formats, from real responses (trimmed).
    one = {"resource": "https://open.spotify.com/artist/S1",
           "relations": [{"target-type": "artist", "artist": {"id": "m1"}}]}
    assert mb_urls_parse(one) == {"S1": "m1"}                      # single resource: bare object
    two = {"urls": [one, {"resource": "https://open.spotify.com/artist/S2", "relations": [
        {"target-type": "artist", "artist": {"id": "x"}}, {"target-type": "artist", "artist": {"id": "y"}}]}]}
    assert mb_urls_parse(two) == {"S1": "m1"} and mb_urls_parse(None) == {}  # ambiguous S2 left out
    meta = [{"artist_mbid": "m1", "mbid": "m1", "tag": {"artist": [
        {"tag": "pop", "count": 42}, {"tag": "country", "count": 28, "genre_mbid": "g"}]}},
        {"artist_mbid": "m2", "mbid": "m2", "tag": {}}]
    assert lb_tags_parse(meta) == {"m1": [("pop", 100), ("country", 67)], "m2": []}

    # artist_infos with the network stubbed: cache first, then an mbid we hold, then the
    # Spotify link, then a name search; a failed batch is neither answered nor cached.
    calls = []
    stubs = {
        "mb_by_spotify": lambda sids: calls.append(("url", tuple(sids))) or {"S1": "m1"},
        "mb_search": lambda n: calls.append(("search", n)) or {"Searched": "m3"}.get(n, ""),
        "lb_tags": lambda ids: calls.append(("tags", tuple(ids))) or {
            "m1": [("metal", 100)], "m3": [("pop", 100)], "m9": [("rock", 100)]},
    }
    real = {k: globals()[k] for k in stubs}
    globals().update(stubs)
    try:
        c = db(":memory:")
        c.execute("INSERT INTO mb VALUES('cached', 'm0', '[[\"doom\", 100]]', ?)", (now_iso(),))
        got = artist_infos(c, [("Cached", "S0", ""), ("Linked", "S1", ""), ("Unlinked", "S5", ""),
                               ("Searched", "", ""), ("Similar", "", "m9")], "test")
        assert got == {"Cached": ("m0", [("doom", 100)]), "Linked": ("m1", [("metal", 100)]),
                       "Unlinked": ("", []), "Searched": ("m3", [("pop", 100)]),
                       "Similar": ("m9", [("rock", 100)])}, got
        assert calls == [("url", ("S1", "S5")), ("search", "Unlinked"), ("search", "Searched"),
                         ("tags", ("m1", "m3", "m9"))], calls
        calls.clear()
        assert artist_infos(c, [("Linked", "S1", ""), ("Unlinked", "S5", "")], "test") == {
            "Linked": ("m1", [("metal", 100)]), "Unlinked": ("", [])} and calls == []   # all cached
        globals()["lb_tags"] = lambda ids: (_ for _ in ()).throw(_Transient("HTTP 503"))
        assert artist_infos(c, [("New", "", "m7")], "test") == {}
        assert c.execute("SELECT COUNT(*) FROM mb WHERE nn='new'").fetchone()[0] == 0
    finally:
        globals().update(real)

    # ADR-0014: NOTIFY_FILTER and the "choice" setting kind.
    assert coerce_setting("notify_filter", "strong") == "strong"
    try:
        coerce_setting("notify_filter", "some"); raise AssertionError("accepted a bad choice")
    except ValueError:
        pass
    saved_filter = CFG.notify_filter
    try:
        favs = {"ghost"}
        CFG.notify_filter = "all"
        assert wants_notice("discovery", ["Nobody"], ["a"], favs)
        CFG.notify_filter = "strong"
        assert wants_notice("known", ["Nobody"], [], favs)
        assert not wants_notice("discovery", ["X"], ["a", "b"], favs)
        assert wants_notice("discovery", ["X"], ["a", "b", "c"], favs)
        CFG.notify_filter = "favorites"
        assert wants_notice("known", ["Tribulation", "Ghost"], [], favs)
        assert not wants_notice("known", ["Metallica"], [], favs)
    finally:
        CFG.notify_filter = saved_filter

    # ADR-0015: picking an artist's tracks out of a track search.
    def tr(uri, name, *artists):
        return {"uri": uri, "name": name, "artists": [{"id": i, "name": n} for i, n in artists]}
    found = [tr("u0", "Feat Song", ("x", "Someone"), ("g", "Ghost")),     # not led by Ghost
             tr("u1", "Mary On A Cross", ("g", "Ghost")),
             tr("u2", "Mary On A Cross - Live", ("g", "Ghost")),          # same title
             tr("u3", "Ghuleh", ("g2", "Ghost")),                          # a namesake
             tr("u4", "Square Hammer", ("g", "Ghost")),
             tr("u5", "Dance Macabre", ("g", "Ghost"))]
    # the id comes from the first track naming Ghost (a feature); its tracks are those it leads
    assert spotify_pick(found, "Ghost") == ("g", ["u1", "u4"]), spotify_pick(found, "Ghost")
    assert spotify_pick(found, "Ghost", known_id="g2") == ("g2", ["u3"])
    assert spotify_pick(found, "Nobody") == ("", [])

    # ADR-0017: a Release's album on Spotify, and two tracks off it.
    def alb(i, name, *artists):
        return {"id": i, "name": name, "artists": [{"name": n} for n in artists]}
    albums = [alb("a0", "Stricken", "Someone Else"),               # same title, other band
              alb("a1", "Stricken (Deluxe Edition)", "Skagos"),
              alb("a2", "Stricken", "Skagos"),
              alb("a3", "Strickenland", "Skagos")]
    assert album_pick(albums, "Skagos", "Stricken")["id"] == "a2"           # exact beats edition
    assert album_pick(albums[:2], "Skagos", "Stricken")["id"] == "a1"       # edition suffix ok
    assert album_pick(albums, "Mortal", "Stricken") is None
    assert album_pick(albums, "Skagos", "") is None
    def at(uri, no, ms, disc=1):
        return {"uri": uri, "track_number": no, "duration_ms": ms, "disc_number": disc}
    assert album_tracks_pick([at("t3", 3, 300_000), at("t1", 1, 40_000), at("t2", 2, 250_000)]) == ["t2", "t3"]
    assert album_tracks_pick([at("s1", 1, 60_000)]) == ["s1"]               # a short single still counts
    assert album_tracks_pick([at("i", 1, 30_000), at("x", 2, 200_000)]) == ["i", "x"]   # too few full ones
    assert album_tracks_pick([at("d2", 1, 200_000, 2), at("d1", 5, 200_000)]) == ["d1", "d2"]

    # ADR-0016: a block takes a match away only when nothing else on it still matches.
    assert taken_by_block(["Broilers"], {"broilers"}, {"slime"})
    assert not taken_by_block(["Feine Sahne Fischfilet", "Dritte Wahl"], {"feinesahnefischfilet"}, {"drittewahl"})
    assert not taken_by_block(["Ghost"], {"broilers"}, set())

    # ADR-0018: one Release across feeds; names with and without "& The …".
    assert release_key("Skagos", "Stricken (Deluxe Edition)") == release_key("SKAGOS", "Stricken")
    assert release_key("Mgła", "Age of Excuse - Remastered") == release_key("Mgła", "Age of Excuse")
    assert release_key("X", "(Untitled)") == "x|untitled"
    assert same_artist("Uncle Acid & The Deadbeats", "Uncle Acid")
    assert same_artist("Uncle Acid", "uncle acid and the deadbeats")
    assert not same_artist("Uncle Acid", "Uncle")
    assert spotify_pick([{"uri": "u1", "name": "Mt. Abraxas",
                          "artists": [{"id": "ua", "name": "Uncle Acid & The Deadbeats"}]}], "Uncle Acid") == ("ua", ["u1"])

    # ADR-0018: Spotify albums as Releases, and who is due for a check.
    sa = {"id": "A1", "name": "Skeletá", "album_type": "album", "total_tracks": 10,
          "release_date": "2026-12-01", "release_date_precision": "day", "artists": [{"name": "Ghost"}]}
    r = spotify_release(sa, "Ghost")
    assert r == {"band": "Ghost", "bands": ["Ghost"], "album": "Skeletá", "url": SPOTIFY_ALBUM_URL + "A1",
                 "type": "Full-length", "genre": "", "date": "2026-12-01"}, r
    assert spotify_release(dict(sa, album_type="single", total_tracks=5), "Ghost")["type"] == "EP"
    assert spotify_release(dict(sa, album_type="single", total_tracks=2), "Ghost")["type"] == "Single"
    assert spotify_release(dict(sa, release_date_precision="year"), "Ghost") is None
    assert spotify_release(dict(sa, artists=[{"name": "Papa"}]), "Ghost")["bands"] == ["Ghost", "Papa"]
    t0 = datetime.datetime(2026, 12, 22, 12, tzinfo=datetime.timezone.utc)
    ago = lambda h: (t0 - datetime.timedelta(hours=h)).isoformat()
    rows = [("a", ago(1), None), ("b", None, None), ("c", ago(50), None), ("fav", ago(21), None),
            ("fav2", ago(2), None)]
    assert feed_due(rows, {"fav", "fav2"}, 3, t0) == ["fav", "b", "c"]          # a Tuesday
    assert feed_due(rows, set(), 10, t0) == ["b", "c", "fav", "fav2", "a"]
    fri = datetime.datetime(2026, 12, 25, 6, tzinfo=datetime.timezone.utc)
    ago = lambda h: (fri - datetime.timedelta(hours=h)).isoformat()
    rows = [("idle", None, "2019-05-01"), ("new", ago(10), "2026-11-01"), ("newer", ago(10), "2026-12-01"),
            ("done", ago(2), "2026-12-20"), ("fav", ago(10), None)]
    assert feed_due(rows, {"fav"}, 4, fri) == ["fav", "newer", "new", "idle"]   # "done": checked today

    # The Spotify release feed end to end on a fresh DB, Spotify stubbed: the first check
    # only lists, the next announces what is new, Metal Archives' copy is not doubled.
    c = db(":memory:")
    today = datetime.date.today()
    day = lambda n: (today - datetime.timedelta(days=n)).isoformat()
    albums = {"sp-ghost": [dict(sa, id="G1", name="Old One", release_date=day(40))],
              "sp-mayhem": [dict(sa, id="M1", name="Daemon (Deluxe)", artists=[{"name": "Mayhem"}],
                               release_date=day(2))]}
    sent = []
    real = {k: globals()[k] for k in ("artist_releases", "notify")}
    globals().update(artist_releases=lambda sp, aid: albums.get(aid, []),
                     notify=lambda title, *a, **k: sent.append(title) or True)
    try:
        c.executemany("INSERT INTO spotify(nn, id, ts) VALUES(?, ?, ?)",
                      [("ghost", "sp-ghost", now_iso()), ("mayhem", "sp-mayhem", now_iso())])
        record_item(c, "release", "known", {"url": "ma:1", "band": "Mayhem", "bands": ["Mayhem"],
                                            "album": "Daemon", "date": "December 20th, 2026"}, False)
        spotify_releases(c, None, ["Ghost", "Mayhem"], {})
        assert sent == [] and c.execute("SELECT COUNT(*) FROM items").fetchone()[0] == 2   # Old One listed
        albums["sp-ghost"].append(dict(sa, id="G2", name="New One", release_date=day(1)))
        c.execute("UPDATE spotify SET checked=?", (ago(30),))
        spotify_releases(c, None, ["Ghost", "Mayhem"], {})
        assert sent == ["Ghost – New One"], sent
        assert c.execute("SELECT latest FROM spotify WHERE nn='ghost'").fetchone()[0] == day(1)
        assert c.execute("SELECT date FROM items WHERE id=?", (SPOTIFY_ALBUM_URL + "G2",)).fetchone()[0] == day(1)
        # and Metal Archives finding a Release that Spotify brought in first leaves it alone
        assert drop_duplicates(c, [{"url": "ma:2", "band": "Ghost", "bands": ["Ghost"], "album": "New One"}]) == []
        assert seen_has(c, "ma:2")
    finally:
        globals().update(real)

    # ADR-0019: from BUNDLE_MIN announcements on, one message; the filtered-out ones stay quiet.
    c = db(":memory:")
    sent = []
    real = {k: globals()[k] for k in ("notify",)}
    globals()["notify"] = lambda title, body, **k: sent.append((title, body)) or True
    saved = CFG.notify_filter
    try:
        rel = lambda i, band: {"url": f"r{i}", "band": band, "bands": [band], "album": f"A{i}",
                               "type": "EP", "genre": "", "date": ""}
        CFG.notify_filter = "all"
        assert announce_releases(c, [rel(1, "Ghost"), rel(2, "Mayhem"), rel(3, "Opeth")], []) == 0
        assert [t for t, _ in sent] == ["Ghost – A1", "Mayhem – A2", "Opeth – A3"]
        sent.clear()
        assert announce_releases(c, [rel(i, f"Band{i}") for i in range(4, 20)], []) == 0
        assert len(sent) == 1 and sent[0][0] == "16 new releases" and "… and 4 more" in sent[0][1], sent
        assert c.execute("SELECT COUNT(*) FROM items WHERE notified=1").fetchone()[0] == 19
        assert seen_has(c, "r19")
        sent.clear()
        CFG.notify_filter = "favorites"   # nobody's a favorite: listed, not announced
        assert announce_releases(c, [rel(i, f"Band{i}") for i in range(20, 25)], []) == 5 and sent == []
    finally:
        globals().update(real)
        CFG.notify_filter = saved

    # Eventim: a day with more than 50 shows across the cities is asked for city by city.
    busy = (datetime.date.today() + datetime.timedelta(days=3)).isoformat()

    def prod(i, city, date):
        return {"productId": f"{city}{i}", "link": f"https://e/{city}{i}", "name": f"Band {city}{i}",
                "attractions": [{"name": f"Band {city}{i}"}],
                "typeAttributes": {"liveEntertainment": {"startDate": date, "location": {"city": city}}}}
    per_city = {"A": [prod(i, "A", busy) for i in range(30)], "B": [prod(i, "B", busy) for i in range(24)]}
    asked = []

    def fake_eventim(p):
        asked.append((p["city_names"], p["date_from"], p["date_to"]))
        if p["date_from"] > busy:
            rows = []
        elif "," in p["city_names"]:
            rows = (per_city["A"] + per_city["B"])[:50]
        else:
            rows = per_city[p["city_names"]]
        return type("R", (), {"json": lambda self: {"products": rows}})()
    real = {k: globals()[k] for k in ("eventim_get",)}
    saved = CFG.concert_cities
    globals()["eventim_get"] = fake_eventim
    CFG.concert_cities = ["A", "B"]
    try:
        assert len(scan_concerts()) == 54
        assert ("A", busy, busy) in asked and ("B", busy, busy) in asked
    finally:
        globals().update(real)
        CFG.concert_cities = saved

    # Search text and hidden column on a fresh DB.
    c = db(":memory:")
    assert "hidden" in [r[1] for r in c.execute("PRAGMA table_info(items)")]
    assert search_text("Ghost live in Köln", json.dumps({"acts": ["Ghost", "The Tribulation"], "city": "Köln"})) \
        == "ghostliveinkoln ghost tribulation koln"
    assert c.execute("SELECT instr(rd_text('x', ?), 'tribul')", (json.dumps({"acts": ["Tribulation"]}),)).fetchone()[0] > 0
    print("selftest OK")


if __name__ == "__main__":
    cmd = sys.argv[1] if len(sys.argv) > 1 else "run"
    if cmd == "auth":
        cmd_auth()
    elif cmd == "once":
        require_env()
        cycle(db())
    elif cmd == "selftest":
        selftest()
    elif cmd == "genre":
        # Tuning aid: why did (or didn't) an artist pass? Needs no credentials. Looks the
        # names up by search, so it is slow while MusicBrainz sheds search load.
        if len(sys.argv) < 3:
            sys.exit('usage: python main.py genre "Artist" ["Artist 2" ...]')
        infos = artist_infos(db(":memory:"), [(n, "", "") for n in sys.argv[2:]], "genre")
        for name in sys.argv[2:]:
            if name not in infos:
                print(f"{name}: lookup failed (MusicBrainz busy?) — try again")
                continue
            mbid, tags = infos[name]
            verdict = {True: "PASS", False: "DROP", None: "UNTAGGED (releases only)"}[genre_verdict(tags)]
            where = f"https://musicbrainz.org/artist/{mbid}" if mbid else "not on MusicBrainz"
            print(f"{name}: {verdict}  ({where})")
            for t, w in tags[:10]:
                print(f"  {w:3d}  {t}  [{_tag_kind(t) or '-'}]")
    elif cmd == "similar":
        # Tuning aid for SIMILAR_SCORE_MIN: the scaled ListenBrainz list of one artist.
        if len(sys.argv) != 3:
            sys.exit('usage: python main.py similar "Artist"')
        mbid = artist_infos(db(":memory:"), [(sys.argv[2], "", "")], "similar").get(sys.argv[2], ("", []))[0]
        if not mbid:
            sys.exit(f"{sys.argv[2]}: not found on MusicBrainz (or MusicBrainz busy)")
        for name, _, score in lb_similar(mbid)[:CFG.similar_limit]:
            print(f"  {score:.2f}  {name}")
    elif cmd == "inherit":
        # Preview only, changes nothing: which untagged taste artists would count as
        # rock/metal (and match concerts) if they took their similar artists' genre.
        con = db()
        names = [n for (n,) in con.execute(
            "SELECT name FROM artists WHERE role='taste' AND verdict='untagged' ORDER BY name")]
        got = inherited_verdicts(con, names)
        by = {v: [n for n, g in got.items() if g[0] == v] for v in ("rock", "other", "unknown")}
        print(f"{len(names)} untagged taste artists: {len(by['rock'])} would count as rock/metal, "
              f"{len(by['other'])} as something else, {len(by['unknown'])} stay unknown\n")
        for v, title in (("rock", "ROCK/METAL"), ("other", "SOMETHING ELSE")):
            print(f"--- {title} ---")
            for n in by[v]:
                _, r, o, ex = got[n]
                print(f"  {n}  ({r} rock / {o} other)" + (f"  e.g. {', '.join(ex)}" if ex and v == "rock" else ""))
            print()
    elif cmd == "run":
        require_env()
        run_loop()
    else:
        sys.exit(f"unknown command: {cmd} (use run|once|auth|selftest|genre|similar|inherit)")
