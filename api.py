"""Companion-app HTTP API (ADR-0011). Started by `main.py run` when API_TOKEN is set.

Plain stdlib HTTP + JSON, bearer-token auth on every route. Meant for the home network
or a VPN: it speaks cleartext HTTP, so don't publish the port to the internet.

  GET  /api/status                      service state, counts, last error
  GET  /api/matches?kind=&match=&city=&within=&min_sources=&q=&hidden=&order=&limit=&offset=
                     match=known|discovery|favorite (favorite: known, by a Favorite artist);
                     within=<days>: dated from today to that many days ahead;
                     min_sources=<n>: known, or similar to at least n of the user's artists;
                     q=<text>: artist, title, venue, city or album contains it;
                     hidden=1: only the hidden ones (default: only the visible ones);
                     matches a Block override took away are left out (ADR-0016)
  GET  /api/cities?match=&within=&min_sources=&q=&hidden=&order=   concert cities with their counts
  PUT  /api/hide       {id, hidden: bool}  hide a match from the list, or show it again
  GET  /api/matches?since=<notified_at>  what was announced after that moment, oldest first
                                         (the app's notification poll, ADR-0012)
  GET  /api/settings                    effective values, env defaults, which are overridden
  PUT  /api/settings   {key: value|null}   null resets a key to its env default
  GET  /api/artists?role=&verdict=&q=&limit=&offset=
  GET  /api/overrides
  PUT  /api/override   {name, mode: "allow"|"block"|null}
  POST /api/scan       {refresh: bool}  scan now; refresh also rebuilds the taste set
  GET  /api/log                         tail of the service log
"""
import json, hmac, threading, datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

API_VERSION = 1


class ApiError(Exception):
    def __init__(self, status, message):
        super().__init__(message)
        self.status = status


def _int(q, key, default, lo, hi):
    try:
        return max(lo, min(hi, int(q.get(key, [default])[0])))
    except ValueError:
        raise ApiError(400, f"{key}: expected a number")


def _one(q, key, allowed):
    v = q.get(key, [""])[0]
    if v and v not in allowed:
        raise ApiError(400, f"{key}: expected one of {', '.join(allowed)}")
    return v


def settings_payload(m, con):
    stored = m.kv_get(con, "settings") or {}
    return {"values": {k: getattr(m.CFG, k) for k in m.SETTINGS},
            "defaults": dict(m.CFG._defaults),
            "overridden": sorted(k for k in stored if k in m.SETTINGS)}


def status(m, con, q, body):
    counts = {"taste": 0, "similar": 0, "untagged": 0, "dropped": 0}
    for role, verdict, n in con.execute("SELECT role, verdict, COUNT(*) FROM artists GROUP BY 1, 2"):
        if verdict == "drop":
            counts["dropped"] += n
        else:
            counts[role] += n
            if verdict == "untagged":
                counts["untagged"] += n
    for kind, n in con.execute("SELECT kind, COUNT(*) FROM items GROUP BY 1"):
        counts[kind + "s"] = n
    counts["favorites"] = len(m.kv_get(con, "favorites") or [])
    pl = m.kv_get(con, "playlist") or {}
    return {"api": API_VERSION, "now": m.now_iso(), "running": m.STATE["running"],
            "next_scan": m.STATE["next_scan"], "last_cycle": m.kv_get(con, "last_cycle_ts"),
            "taste_refreshed": m.kv_get(con, "taste_ts"),
            # A failed taste refresh (e.g. MusicBrainz down, ADR-0013) does not fail the
            # cycle — it rides on the cached sets — but the app must still hear about it.
            "last_error": m.kv_get(con, "last_error") or m.kv_get(con, "taste_error") or "",
            "concert_last_error": m.kv_get(con, "concert_last_error") or "",
            "spotify_reauth_needed": bool(m.kv_get(con, "reauth_nagged")),
            "last_log": m.LOG[-1] if m.LOG else "",
            "releases_enabled": m.CFG.releases_enabled, "concert_cities": m.CFG.concert_cities,
            "genre_filter": m.CFG.genre_filter, "counts": counts,
            # ADR-0015: the Discovery playlist; needs_auth until Spotify is re-authorized
            "playlist": {"enabled": m.CFG.discovery_playlist, "url": pl.get("url", ""),
                         "tracks": len(pl.get("uris") or []), "artists": pl.get("artists", 0),
                         "needs_auth": bool(pl.get("needs_auth")) and m.CFG.discovery_playlist},
            "spotify_error": m.kv_get(con, "spotify_error") or ""}


def _sql_functions(m, con):
    """Registers the per-request SQL functions the Match list filters on; returns the
    Favorite artists (ADR-0014) as artist keys.

    rd_fav(data):     a Favorite artist is among the match's artists.
    rd_blocked(data): a Block override has taken the match away (ADR-0016): one of its
                      artists is blocked and none of the others still matches. Computed on
                      read, so lifting the block brings the match straight back."""
    favs = m.norm_set(m.kv_get(con, "favorites") or [])
    blocked = {nn for nn, o in m.get_overrides(con).items() if o["mode"] == "block"}
    live = (m.norm_set(m.kv_get(con, "taste") or []) | set(m.kv_get(con, "similar") or {})) - blocked

    def keys(data):
        return {m.artist_key(a) for a in m.item_artists(json.loads(data or "{}"))}

    con.create_function("rd_fav", 1, lambda data: int(bool(keys(data) & favs)))
    con.create_function("rd_blocked", 1, lambda data: int(bool(
        blocked and (k := keys(data)) & blocked and not k & live)))
    return favs


def _filter(m, q):
    """WHERE clauses shared by the match list and its city counts, plus the effective order.
    Needs `_sql_functions` registered on the connection first."""
    kind = _one(q, "kind", ("release", "concert"))
    match = _one(q, "match", ("known", "discovery", "favorite"))
    order = _one(q, "order", ("seen", "date")) or "seen"
    since = q.get("since", [""])[0]
    where, args = [], []
    if since:   # ISO timestamps from now_iso() sort as text
        order = "announced"
        where.append("notified_at>?"); args.append(since)
    else:       # hidden ones only on request; the notification poll ignores hiding
        where.append("hidden=?"); args.append(1 if _one(q, "hidden", ("0", "1")) == "1" else 0)
        where.append("rd_blocked(data)=0")
    if kind:
        where.append("kind=?"); args.append(kind)
    if match == "favorite":   # a Known-artist match by a Favorite artist
        where.append("match='known' AND rd_fav(data)=1")
    elif match:
        where.append("match=?"); args.append(match)
    today = datetime.date.today()
    if order == "date":   # "what's coming up": dated items from today on, soonest first
        where.append("date>=?"); args.append(today.isoformat())
    if "within" in q:     # dated from today to `within` days ahead
        where.append("date>=? AND date<=?")
        args += [today.isoformat(), (today + datetime.timedelta(days=_int(q, "within", 0, 0, 3650))).isoformat()]
    if "min_sources" in q:   # drop weak discoveries: similar to fewer than n of the user's artists
        where.append("(match='known' OR json_array_length(json_extract(data, '$.sources'))>=?)")
        args.append(_int(q, "min_sources", 1, 1, 1000))
    text = m.normalize(q.get("q", [""])[0])
    if text:   # artist, title, venue, city or album — spelling-tolerant like the matching
        where.append("instr(rd_text(title, data), ?)>0"); args.append(text)
    return where, args, order


def matches(m, con, q, body):
    favs = _sql_functions(m, con)
    where, args, order = _filter(m, q)
    city = q.get("city", [""])[0]
    if city:   # only concerts have a city, so this also narrows to concerts
        where.append("json_extract(data, '$.city')=?"); args.append(city)
    sql = ("SELECT id, kind, match, title, date, url, notified, data, ts, notified_at, hidden FROM items"
           + " WHERE " + " AND ".join(where)
           + {"date": " ORDER BY date ASC, ts DESC", "announced": " ORDER BY notified_at ASC",
              "seen": " ORDER BY ts DESC"}[order]
           + " LIMIT ? OFFSET ?")
    rows = con.execute(sql, args + [_int(q, "limit", 50, 1, 200), _int(q, "offset", 0, 0, 10**9)]).fetchall()
    # ADR-0015: Spotify artist ids, where known, so the app can open the artist directly
    names = {n for r in rows for n in m.item_artists(json.loads(r[7]))}
    keys = {m.artist_key(n): n for n in names}
    spotify = {}
    for i in range(0, len(keys), 500):
        chunk = list(keys)[i:i + 500]
        spotify.update(con.execute(
            f"SELECT nn, id FROM spotify WHERE id<>'' AND nn IN ({','.join('?' * len(chunk))})", chunk))
    items = []
    for i, k, mt, t, d, u, n, data, ts, na, h in rows:
        x = json.loads(data)
        artists = m.item_artists(x)
        items.append(dict(
            x, id=i, kind=k, match=mt, title=t, date=d, url=u, notified=bool(n), seen=ts,
            notified_at=na or "", hidden=bool(h),
            favorite=mt == "known" and bool(m.norm_set(artists) & favs),
            spotify={a: spotify[m.artist_key(a)] for a in artists if m.artist_key(a) in spotify}))
    return {"items": items}


def cities(m, con, q, body):
    _sql_functions(m, con)
    where, args, _ = _filter(m, dict(q, kind=["concert"]))
    rows = con.execute("SELECT json_extract(data, '$.city') AS c, COUNT(*) FROM items WHERE "
                       + " AND ".join(where) + " GROUP BY c HAVING c<>'' ORDER BY COUNT(*) DESC, c", args)
    return {"cities": [{"city": c, "count": n} for c, n in rows]}


def hide(m, con, q, body):
    if not isinstance(body, dict) or not isinstance(body.get("id"), str) or not isinstance(body.get("hidden"), bool):
        raise ApiError(400, 'expected {"id": "...", "hidden": true|false}')
    cur = con.execute("UPDATE items SET hidden=? WHERE id=?", (int(body["hidden"]), body["id"]))
    if not cur.rowcount:
        raise ApiError(404, "no such match")
    return {"id": body["id"], "hidden": body["hidden"]}


def get_settings(m, con, q, body):
    return settings_payload(m, con)


def put_settings(m, con, q, body):
    if not isinstance(body, dict) or not body:
        raise ApiError(400, "expected an object of setting: value")
    stored = dict(m.kv_get(con, "settings") or {})
    for key, value in body.items():
        if key not in m.SETTINGS:
            raise ApiError(400, f"unknown setting: {key}")
        if value is None:
            stored.pop(key, None)
        else:
            try:
                stored[key] = m.coerce_setting(key, value)
            except ValueError as ex:
                raise ApiError(400, str(ex))
    m.kv_set(con, "settings", stored)
    m.CFG.apply(stored)
    m.WAKE.set()   # act on it now; a changed taste_sig makes that cycle rebuild the taste set
    return settings_payload(m, con)


def artists(m, con, q, body):
    role = _one(q, "role", ("taste", "similar"))
    verdict = _one(q, "verdict", ("pass", "untagged", "drop"))
    where, args = [], []
    if role:
        where.append("a.role=?"); args.append(role)
    if verdict:
        where.append("a.verdict=?"); args.append(verdict)
    if q.get("q", [""])[0].strip():
        where.append("a.name LIKE ? ESCAPE '\\'")
        args.append("%" + q["q"][0].strip().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%")
    cond = " WHERE " + " AND ".join(where) if where else ""
    total = con.execute("SELECT COUNT(*) FROM artists a" + cond, args).fetchone()[0]
    rows = con.execute(
        "SELECT a.name, a.role, a.verdict, a.sources, t.tags, o.mode FROM artists a "
        "LEFT JOIN mb t ON t.nn=a.nn LEFT JOIN overrides o ON o.nn=a.nn" + cond
        + " ORDER BY a.name COLLATE NOCASE LIMIT ? OFFSET ?",
        args + [_int(q, "limit", 100, 1, 500), _int(q, "offset", 0, 0, 10**9)])
    favs = m.norm_set(m.kv_get(con, "favorites") or [])
    return {"total": total, "artists": [
        {"name": n, "role": r, "verdict": v, "sources": json.loads(s or "[]"),
         "tags": [t[0] for t in json.loads(tags or "[]")[:5]], "override": mode,
         "favorite": r == "taste" and m.normalize(n) in favs}
        for n, r, v, s, tags, mode in rows]}


def overrides(m, con, q, body):
    return {"overrides": [{"name": n, "mode": mode, "since": ts} for n, mode, ts in con.execute(
        "SELECT name, mode, ts FROM overrides ORDER BY name COLLATE NOCASE")]}


def put_override(m, con, q, body):
    name = body.get("name") if isinstance(body, dict) else None
    mode = body.get("mode") if isinstance(body, dict) else None
    if not isinstance(name, str) or not name.strip() or len(name) > 200:
        raise ApiError(400, "name: expected an artist name")
    if mode not in ("allow", "block", None):
        raise ApiError(400, 'mode: expected "allow", "block" or null')
    key = m.artist_key(name)
    if mode is None:
        con.execute("DELETE FROM overrides WHERE nn=?", (key,))
    else:
        con.execute("INSERT OR REPLACE INTO overrides(nn, name, mode, ts) VALUES(?, ?, ?, ?)",
                    (key, name.strip(), mode, m.now_iso()))
    if mode != "block":
        # A block bites at match time. Allowing an artist, or lifting an override, changes
        # who is in the taste set at all — that needs the set rebuilt.
        m.kv_set(con, "taste_ts", None)
        m.WAKE.set()
    return overrides(m, con, q, body)


def scan(m, con, q, body):
    if isinstance(body, dict) and body.get("refresh"):
        m.kv_set(con, "taste_ts", None)
    m.WAKE.set()
    return {"queued": True, "running": m.STATE["running"]}


def log_tail(m, con, q, body):
    return {"lines": list(m.LOG)}


ROUTES = {
    ("GET", "/api/status"): status, ("GET", "/api/matches"): matches, ("GET", "/api/cities"): cities,
    ("GET", "/api/settings"): get_settings, ("PUT", "/api/settings"): put_settings,
    ("GET", "/api/artists"): artists, ("GET", "/api/overrides"): overrides,
    ("PUT", "/api/override"): put_override, ("POST", "/api/scan"): scan,
    ("PUT", "/api/hide"): hide,
    ("GET", "/api/log"): log_tail,
}


def make_handler(m):
    class Handler(BaseHTTPRequestHandler):
        server_version = "release-discovery"

        def log_message(self, *a):  # keep per-request noise out of the service log
            pass

        def _send(self, status, payload):
            data = json.dumps(payload, ensure_ascii=False).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def _handle(self):
            url = urlparse(self.path)
            try:
                given = self.headers.get("Authorization", "")
                if not hmac.compare_digest(given.encode(), b"Bearer " + m.CFG.api_token.encode()):
                    raise ApiError(401, "missing or wrong API token")
                fn = ROUTES.get((self.command, url.path.rstrip("/")))
                if not fn:
                    raise ApiError(404, "no such endpoint")
                body = None
                n = int(self.headers.get("Content-Length") or 0)
                if n > 65536:
                    raise ApiError(413, "request body too large")
                if n:
                    try:
                        body = json.loads(self.rfile.read(n))
                    except ValueError:
                        raise ApiError(400, "body is not valid JSON")
                con = m.db()
                try:
                    self._send(200, fn(m, con, parse_qs(url.query), body))
                finally:
                    con.close()
            except ApiError as ex:
                self._send(ex.status, {"error": str(ex)})
            except Exception as ex:
                m.log(f"api: {self.command} {url.path} failed ({type(ex).__name__}: {ex})")
                self._send(500, {"error": "internal error — see the service log"})

        do_GET = do_PUT = do_POST = _handle

    return Handler


def start(m, port=None):
    srv = ThreadingHTTPServer(("0.0.0.0", m.CFG.api_port if port is None else port), make_handler(m))
    threading.Thread(target=srv.serve_forever, daemon=True, name="api").start()
    return srv
