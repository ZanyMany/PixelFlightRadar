"""Pulls live aircraft positions from adsb.lol and publishes them to the `data` branch.

Runs in a loop for RUN_SECONDS so the map gets a fresh snapshot about every EVERY seconds.

Files published on the `data` branch (one amended commit, force-pushed):
  live.json    {"v":2, "now":<unix s>, "every":<s>, "ac":[row, ...]}
               row = [hex, callsign, type, registration, lat, lon, alt_ft (-1 = on ground),
                      ground_speed_kt, track_deg, vertical_rate_fpm, position_time,
                      category, route, emergency]
               emergency is adsb.lol's emergency status (e.g. "general", "nordo") or "".
               route is "ORG-DST" (IATA) only when the VRS standing-data route for the
               callsign is consistent with the aircraft's position and track, otherwise "".
  trails.json  {"now":<unix s>, "tr":{hex:[t0, lat0, lon0, dt, dlat, dlon, ...]}}
               recent reported positions (never extrapolated). t0 is seconds before `now`,
               lat/lon are 1/1000 degree; following triples are deltas from the previous one.

Only on the main branch (or with PUBLISH=1) is anything pushed; otherwise: the files are written to out/.
"""
import json, math, os, queue, re, subprocess, threading, time, urllib.error, urllib.request

RUN_SECONDS = int(os.environ.get("RUN_SECONDS", "540"))
EVERY = int(os.environ.get("EVERY", "60"))
REPO = os.environ.get("GITHUB_REPOSITORY", "")
TOKEN = os.environ.get("GITHUB_TOKEN", "")
REF = os.environ.get("GITHUB_REF", "")
_pub = os.environ.get("PUBLISH", "")
PUBLISH = _pub == "1" or (_pub != "0" and REF == "refs/heads/main")
UA = {"User-Agent": f"PixelFlightRadar (github.com/{REPO})"}

TRAIL_MIN_GAP = 45        # seconds between stored trail points
TRAIL_KEEP = 20 * 60      # seconds of trail history kept
TRAIL_MAX = 20            # points per aircraft

cfg = json.load(open("config.json"))
radius = min(250, int(cfg.get("radius_nm", 250)))

trails = {}   # hex -> [[ts, lat, lon], ...]


class RateLimited(Exception):
    def __init__(self, wait):
        super().__init__(f"rate limited (retry after {wait:.0f}s)")
        self.wait = wait


def http_json(url, body=None, headers=None, timeout=25, tries=2):
    """GET (or POST JSON) and parse JSON. Retries network errors once; never retries a 429
    immediately, it raises RateLimited so the caller can slow down."""
    h = dict(UA)
    h.update(headers or {})
    data = None
    if body is not None:
        data = json.dumps(body).encode()
        h["Content-Type"] = "application/json"
    last = None
    for i in range(tries):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, data=data, headers=h), timeout=timeout) as r:
                raw = r.read()
            try:
                return json.loads(raw)
            except ValueError:
                raise ValueError(f"not JSON ({len(raw)} bytes): {raw[:120]!r}")
        except urllib.error.HTTPError as e:
            if e.code == 429:
                try:
                    wait = float(e.headers.get("Retry-After") or 10)
                except ValueError:
                    wait = 10
                raise RateLimited(min(60, max(2, wait)))
            last = e
            if 400 <= e.code < 500:
                break
        except Exception as e:  # network error or bad JSON
            last = e
        time.sleep(1.5 * (i + 1))
    raise last


def load_previous():
    """Carry trails over from the last run via the GitHub API (not the CDN)."""
    if not (TOKEN and REPO):
        return
    hdr = {"Authorization": f"Bearer {TOKEN}", "Accept": "application/vnd.github.raw+json"}
    for name in ("trails.json",):
        try:
            d = http_json(f"https://api.github.com/repos/{REPO}/contents/{name}?ref=data", headers=hdr, tries=1)
        except Exception as e:
            print(f"no previous {name}: {e}")
            continue
        if isinstance(d, dict):
            now = d.get("now", 0)
            for h, enc in d.get("tr", {}).items():
                pts, t, la, lo = [], 0, 0, 0
                for i in range(0, len(enc) - 2, 3):
                    if i == 0:
                        t, la, lo = now - enc[0], enc[1], enc[2]
                    else:
                        t, la, lo = t + enc[i], la + enc[i + 1], lo + enc[i + 2]
                    pts.append([round(t, 1), la / 1000, lo / 1000])
                if pts:
                    trails[h] = pts
    print(f"carried over {len(trails)} trails")


GAP_MIN, GAP_MAX = 0.6, 6.0
gaps = {"adsb.lol": GAP_MIN, "adsb.fi": 1.1}   # seconds between requests per source, adapted to rate limiting
previous = {}             # hex -> row from the last published snapshot


# Two free sources serve the same kind of data with separate rate limits, so the areas are
# split between them and polled in parallel, each source paced on its own. An area a source
# fails is retried once on the other one.
SOURCES = {
    "adsb.lol": ("https://api.adsb.lol/v2/point/{lat}/{lon}/{r}", 0.6),
    "adsb.fi": ("https://opendata.adsb.fi/api/v2/lat/{lat}/lon/{lon}/dist/{r}", 1.1),   # documented limit: 1 request/s
}


def to_row(a, now):
    seen = a.get("seen_pos", 0) or 0
    if "lat" not in a or "lon" not in a or "hex" not in a or seen > 120:
        return None
    alt = a.get("alt_baro", a.get("alt_geom"))
    if alt == "ground":
        alt = -1
    elif not isinstance(alt, (int, float)):
        alt = 0
    emer = a.get("emergency")
    trk = a.get("track", a.get("true_heading", a.get("mag_heading")))
    rate = a.get("baro_rate", a.get("geom_rate"))
    return [
        a["hex"].replace("~", ""),
        (a.get("flight") or "").strip(),
        a.get("t", "") or "",
        a.get("r", "") or "",
        round(a["lat"], 4),
        round(a["lon"], 4),
        int(alt),
        round(a.get("gs", 0) or 0),
        round(trk or 0),
        int(rate or 0),
        round(now - seen, 1),
        a.get("category", "") or "",
        "",
        emer if emer not in ("none", None) else "",
    ]


def grab():
    planes, failed, lock = {}, [], threading.Lock()
    newest = [0]
    todo = {name: queue.Queue() for name in SOURCES}
    names = list(SOURCES)
    for i, p in enumerate(cfg["points"]):
        todo[names[i % len(names)]].put((p, False))

    def work(src, q):
        url, gmin = SOURCES[src]
        other = next(n for n in names if n != src)
        while True:
            try:
                (name, lat, lon), retried = q.get_nowait()
            except queue.Empty:
                return
            try:
                d = http_json(url.format(lat=lat, lon=lon, r=radius))
                gaps[src] = max(gmin, gaps[src] * 0.9)
            except Exception as e:
                if isinstance(e, RateLimited):
                    gaps[src] = min(GAP_MAX, gaps[src] * 1.6)
                    time.sleep(e.wait)
                else:
                    print(f"{name} via {src}: {e}")
                with lock:
                    if retried:
                        failed.append(name)
                    else:
                        todo[other].put(((name, lat, lon), True))
                continue
            finally:
                time.sleep(gaps[src])
            now = d.get("now") or time.time() * 1000
            now = now / 1000 if now > 1e11 else now
            with lock:
                newest[0] = max(newest[0], now)
                for a in d.get("ac") or d.get("aircraft") or []:
                    row = to_row(a, now)
                    if row and not (row[0] in planes and planes[row[0]][10] >= row[10]):
                        planes[row[0]] = row

    # each source works through its own areas, then takes over any the other hasn't reached
    def run(src):
        work(src, todo[src])
        work(src, todo[next(n for n in names if n != src)])

    threads = [threading.Thread(target=run, args=(n,)) for n in names]
    for t in threads:
        t.start()
    for t in threads:
        t.join()
    newest = newest[0]
    snap_now = round(newest or time.time(), 1)
    carried = 0
    if failed:
        # Regions that failed this cycle: keep aircraft from the previous snapshot whose last
        # reported position is still recent. Their original position time is kept, so the map
        # knows exactly how old each position is.
        for h, row in previous.items():
            if h not in planes and snap_now - row[10] <= 150:
                planes[h] = row
                carried += 1
        print(f"{len(failed)} regions failed ({', '.join(failed)}); carried {carried} recent aircraft; gaps " + ", ".join(f"{k} {v:.1f}s" for k, v in gaps.items()))
    # "every" tells the page when to expect the next snapshot: the real cycle length, which
    # is longer than EVERY when polling all areas takes longer than that.
    return {"v": 2, "now": snap_now, "every": max(EVERY, round(last_cycle)), "ac": list(planes.values())}


def dist_nm(a, b):
    p1, p2 = math.radians(a[0]), math.radians(b[0])
    dl = math.radians(b[1] - a[1])
    h = math.sin((p2 - p1) / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 6875.5 * math.asin(min(1, math.sqrt(h)))


def bearing(a, b):
    p1, p2 = math.radians(a[0]), math.radians(b[0])
    dl = math.radians(b[1] - a[1])
    y = math.sin(dl) * math.cos(p2)
    x = math.cos(p1) * math.sin(p2) - math.sin(p1) * math.cos(p2) * math.cos(dl)
    return (math.degrees(math.atan2(y, x)) + 360) % 360


# ---------- routes ----------
# Route data: the Virtual Radar Server standing data (the same files adsb.lol serves routes from).
# A route is only published when the aircraft is where that route says it should be: inside a
# narrow corridor between the two airports and, away from them, heading for the destination.
VRS_BULK = "https://vrs-standing-data.adsb.lol/"
VRS_GH = "https://raw.githubusercontent.com/vradarserver/standing-data/main/"
route_db = {}        # normalised callsign -> "ICAO-ICAO[-ICAO]"
airport_db = {}      # ICAO/code -> (iata, lat, lon)
gh_loaded = set()    # per-file fallback: files already fetched
bulk_ok = False
CS_RE = re.compile(r"^([A-Z]{3})(\d[A-Z0-9]*)$")


def norm_callsign(cs):
    m = CS_RE.match(cs)
    if not m:
        return None
    code, num = m.groups()
    num = num.lstrip("0")
    if not num or not num[0].isdigit():
        num = "0" + num
    if len(num) > 4 or not re.match(r"^\d+[A-Z]{0,2}$", num):
        return None
    return code + num


def http_text(url, timeout=60):
    with urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=timeout) as r:
        raw = r.read()
    if url.endswith(".gz"):
        import gzip
        raw = gzip.decompress(raw)
    return raw.decode("utf-8-sig", "replace")


def parse_routes(text):
    for line in text.splitlines():
        f = line.split(",")
        if len(f) >= 5 and f[0] != "Callsign" and f[4] and f[4] != "unknown":
            route_db[f[0]] = f[4].strip().strip('"')


def parse_airports(text):
    import csv, io
    for f in csv.reader(io.StringIO(text)):
        if len(f) >= 8 and f[0] != "Code":
            try:
                airport_db[f[0]] = (f[3], float(f[6]), float(f[7]))
            except ValueError:
                pass


def load_route_data():
    global bulk_ok
    try:
        parse_routes(http_text(VRS_BULK + "routes.csv.gz"))
        parse_airports(http_text(VRS_BULK + "airports.csv.gz"))
        bulk_ok = len(route_db) > 1000 and len(airport_db) > 1000
    except Exception as e:
        print("route data (bulk):", e)
    print(f"route data: {len(route_db)} routes, {len(airport_db)} airports"
          + ("" if bulk_ok else "; falling back to per-airline files"))


def gh_file(path, parser):
    if path in gh_loaded:
        return
    gh_loaded.add(path)
    try:
        parser(http_text(VRS_GH + path, timeout=20))
    except Exception:
        pass


def lookup_route_fallback(norm, budget):
    """Per-file lookups from the standing-data repository when the bulk files are unavailable."""
    code, digit = norm[:3], norm[3]
    for path in (f"routes/schema-01/{code[0]}/{code}-all.csv", f"routes/schema-01/{code[0]}/{code}-{digit}.csv"):
        if norm in route_db:
            break
        if path not in gh_loaded:
            if budget[0] <= 0:
                return
            budget[0] -= 1
            gh_file(path, parse_routes)
    for ap in route_db.get(norm, "").split("-"):
        if ap and ap not in airport_db and budget[0] > 0:
            p = f"airports/schema-01/{ap[0]}/{ap[:2]}.csv"
            if p not in gh_loaded:
                budget[0] -= 1
                gh_file(p, parse_airports)


def plausible_leg(codes, pos, trk):
    best, bx = None, 1e18
    for a, b in zip(codes, codes[1:]):
        A, B = airport_db.get(a), airport_db.get(b)
        if not (A and B and A[0] and B[0]):
            continue
        pa, pb = (A[1], A[2]), (B[1], B[2])
        ab = dist_nm(pa, pb)
        if ab < 40:
            continue
        ap, pb_d = dist_nm(pa, pos), dist_nm(pos, pb)
        excess = ap + pb_d - ab
        if excess > max(25, 0.07 * ab):
            continue
        if ap > 25 and pb_d > 40 and abs((bearing(pos, pb) - trk + 540) % 360 - 180) > 50:
            continue
        if excess < bx:
            best, bx = f"{A[0]}-{B[0]}", excess
    return best or ""


def lookup_routes(data):
    budget = [0 if bulk_ok else 40]
    found = 0
    for row in data["ac"]:
        row[12] = ""
        if row[6] < 0 or row[7] < 80:          # on the ground or slow: no route shown
            continue
        norm = norm_callsign(row[1])
        if not norm:
            continue
        if not bulk_ok and norm not in route_db:
            lookup_route_fallback(norm, budget)
        codes = route_db.get(norm)
        if not codes:
            continue
        row[12] = plausible_leg(codes.split("-"), (row[4], row[5]), row[8])
        found += bool(row[12])
    return found


def update_trails(data):
    now = data["now"]
    live = set()
    for row in data["ac"]:
        h, lat, lon, ts = row[0], row[4], row[5], row[10]
        live.add(h)
        tr = trails.setdefault(h, [])
        if tr and abs(lon - tr[-1][2]) > 180:   # crossed the antimeridian: keep it simple, restart
            tr.clear()
        if not tr or ts - tr[-1][0] >= TRAIL_MIN_GAP:
            tr.append([ts, lat, lon])
        del tr[:-TRAIL_MAX]
    for h in list(trails):
        tr = [p for p in trails[h] if now - p[0] <= TRAIL_KEEP]
        if not tr or h not in live and now - tr[-1][0] > 180:
            del trails[h]
        else:
            trails[h] = tr
    out = {}
    for h, tr in trails.items():
        if len(tr) < 2 or h not in live:
            continue
        enc, pt, pla, plo = [], None, None, None
        for t, la, lo in tr:
            T, A, O = round(t), round(la * 1000), round(lo * 1000)
            if pt is None:
                enc += [round(now - t), A, O]
            else:
                enc += [T - pt, A - pla, O - plo]
            pt, pla, plo = T, A, O
        out[h] = enc
    return {"now": now, "tr": out}


def publish(files):
    os.makedirs("out", exist_ok=True)
    for name, data in files.items():
        with open(f"out/{name}", "w") as f:
            json.dump(data, f, separators=(",", ":"))
    if not (TOKEN and PUBLISH):
        print("dry run: wrote", ", ".join(f"out/{n} ({os.path.getsize('out/' + n)} B)" for n in files))
        return
    remote = f"https://x-access-token:{TOKEN}@github.com/{REPO}.git"
    run = lambda *c: subprocess.run(c, cwd="out", check=True, capture_output=True)
    if not os.path.isdir("out/.git"):
        run("git", "init", "-q", "-b", "data")
        run("git", "config", "user.name", "radar-bot")
        run("git", "config", "user.email", "radar-bot@users.noreply.github.com")
    run("git", "add", *files)
    first = not os.path.exists("out/.git/refs/heads/data")
    run("git", "commit", "-q", "--allow-empty" if first else "--amend", "-m", "live flight data")
    run("git", "push", "-q", "-f", remote, "data")


last_cycle = 0.0


def main():
    global last_cycle
    load_previous()
    load_route_data()
    start = time.time()
    while True:
        t0 = time.time()
        data = grab()
        if not data["ac"]:
            print("no aircraft received; not publishing an empty snapshot")
        else:
            try:
                found = lookup_routes(data)
            except Exception as e:  # routes are optional
                found = 0
                print("routes failed:", e)
            tr = update_trails(data)
            previous.clear()
            previous.update({row[0]: row for row in data["ac"]})
            try:
                publish({"live.json": data, "trails.json": tr})
                print(f"published {len(data['ac'])} aircraft, {found} with plausible routes, "
                      f"{len(tr['tr'])} trails in {time.time() - t0:.0f}s")
            except subprocess.CalledProcessError as e:
                print("push failed:", e.stderr.decode()[-400:])
        last_cycle = time.time() - t0
        if time.time() - start + EVERY > RUN_SECONDS:
            break
        time.sleep(max(5, EVERY - (time.time() - t0)))


if __name__ == "__main__":
    main()
