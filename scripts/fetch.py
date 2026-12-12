"""Pulls live aircraft positions from adsb.lol and publishes them to the `data` branch.

Runs in a loop for RUN_SECONDS so the map gets a fresh snapshot about every EVERY seconds.

Files published on the `data` branch (one amended commit, force-pushed):
  live.json    {"v":2, "now":<unix s>, "every":<s>, "ac":[row, ...]}
               row = [hex, callsign, type, registration, lat, lon, alt_ft (-1 = on ground),
                      ground_speed_kt, track_deg, vertical_rate_fpm, position_time,
                      category, route, emergency]
               emergency is adsb.lol's emergency status (e.g. "general", "nordo") or "".
               route is "ORG-DST" (IATA) only when adsb.lol's route database has a plausible
               route for the callsign at the aircraft's position, otherwise "".
  trails.json  {"now":<unix s>, "tr":{hex:[t0, lat0, lon0, dt, dlat, dlon, ...]}}
               recent reported positions (never extrapolated). t0 is seconds before `now`,
               lat/lon are 1/1000 degree; following triples are deltas from the previous one.
  routes.json  callsign -> [route or "", looked-up time]; a cache so each callsign is only
               looked up a few times a day.

Only on the main branch (or with PUBLISH=1) is anything pushed; otherwise: the files are written to out/.
"""
import json, math, os, re, subprocess, time, urllib.error, urllib.request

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
ROUTE_TTL = 6 * 3600      # re-check a callsign's route after this long
ROUTE_MISS_TTL = 2 * 3600
ROUTE_BATCH = 100
ROUTE_PER_CYCLE = 300     # at most this many callsigns looked up per cycle
AIRLINE_CS = re.compile(r"^[A-Z]{3}[0-9][0-9A-Z]{0,4}$")

cfg = json.load(open("config.json"))
radius = min(250, int(cfg.get("radius_nm", 250)))

trails = {}   # hex -> [[ts, lat, lon], ...]
routes = {}   # callsign -> [route, looked_up]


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
    """Carry trails and the route cache over from the last run via the GitHub API (not the CDN)."""
    if not (TOKEN and REPO):
        return
    hdr = {"Authorization": f"Bearer {TOKEN}", "Accept": "application/vnd.github.raw+json"}
    for name in ("trails.json", "routes.json"):
        try:
            d = http_json(f"https://api.github.com/repos/{REPO}/contents/{name}?ref=data", headers=hdr, tries=1)
        except Exception as e:
            print(f"no previous {name}: {e}")
            continue
        if name == "routes.json" and isinstance(d, dict):
            routes.update({k: v for k, v in d.items() if isinstance(v, list) and len(v) == 2})
        elif name == "trails.json" and isinstance(d, dict):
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
    print(f"carried over {len(trails)} trails, {len(routes)} cached routes")


GAP_MIN, GAP_MAX = 1.0, 6.0
gap = GAP_MIN             # seconds between requests to adsb.lol, adapted to rate limiting
previous = {}             # hex -> row from the last published snapshot


def grab():
    global gap
    planes, newest, failed = {}, 0, []
    for name, lat, lon in cfg["points"]:
        try:
            d = http_json(f"https://api.adsb.lol/v2/point/{lat}/{lon}/{radius}")
            gap = max(GAP_MIN, gap * 0.9)
        except RateLimited as e:
            failed.append(name)
            gap = min(GAP_MAX, gap * 1.6)
            time.sleep(e.wait)
            continue
        except Exception as e:
            failed.append(name)
            print(f"{name}: {e}")
            continue
        finally:
            time.sleep(gap)
        now = (d.get("now") or time.time() * 1000) / 1000
        newest = max(newest, now)
        for a in d.get("ac", []):
            if "lat" not in a or "lon" not in a or "hex" not in a:
                continue
            seen = a.get("seen_pos", 0) or 0
            if seen > 120:
                continue
            ts = round(now - seen, 1)
            h = a["hex"]
            if h in planes and planes[h][10] >= ts:
                continue
            alt = a.get("alt_baro", a.get("alt_geom"))
            if alt == "ground":
                alt = -1
            elif not isinstance(alt, (int, float)):
                alt = 0
            emer = a.get("emergency")
            trk = a.get("track", a.get("true_heading", a.get("mag_heading")))
            rate = a.get("baro_rate", a.get("geom_rate"))
            planes[h] = [
                h,
                (a.get("flight") or "").strip(),
                a.get("t", "") or "",
                a.get("r", "") or "",
                round(a["lat"], 4),
                round(a["lon"], 4),
                int(alt),
                round(a.get("gs", 0) or 0),
                round(trk or 0),
                int(rate or 0),
                ts,
                a.get("category", "") or "",
                "",
                emer if emer not in ("none", None) else "",
            ]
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
        print(f"{len(failed)} regions failed ({', '.join(failed)}); carried {carried} recent aircraft; gap {gap:.1f}s")
    return {"v": 2, "now": snap_now, "every": EVERY, "ac": list(planes.values())}


def dist_nm(a, b):
    p1, p2 = math.radians(a[0]), math.radians(b[0])
    dl = math.radians(b[1] - a[1])
    h = math.sin((p2 - p1) / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 6875.5 * math.asin(min(1, math.sqrt(h)))


def pick_leg(airports, pos):
    """For multi-leg routes keep the leg the aircraft is most plausibly flying."""
    best, bd = None, 1e18
    for a, b in zip(airports, airports[1:]):
        if not (a.get("iata") and b.get("iata")):
            continue
        A, B = (a["lat"], a["lon"]), (b["lat"], b["lon"])
        excess = dist_nm(A, pos) + dist_nm(pos, B) - dist_nm(A, B)
        if excess < bd:
            best, bd = f"{a['iata']}-{b['iata']}", excess
    return best or ""


def lookup_routes(data):
    now = time.time()
    want = []
    for row in data["ac"]:
        cs = row[1]
        if not AIRLINE_CS.match(cs) or row[6] < 0:
            continue
        c = routes.get(cs)
        if c and now - c[1] < (ROUTE_TTL if c[0] else ROUTE_MISS_TTL):
            continue
        want.append({"callsign": cs, "lat": row[4], "lng": row[5]})
    want = want[:ROUTE_PER_CYCLE]
    found = 0
    for i in range(0, len(want), ROUTE_BATCH):
        batch = want[i:i + ROUTE_BATCH]
        try:
            res = http_json("https://api.adsb.lol/api/0/routeset", body={"planes": batch}, timeout=30, tries=1)
        except RateLimited as e:
            print("routeset:", e)
            break
        except Exception as e:
            print("routeset:", e)
            break
        got = {}
        for r in res if isinstance(res, list) else []:
            if not isinstance(r, dict) or not r.get("callsign"):
                continue
            pos = next(((p["lat"], p["lng"]) for p in batch if p["callsign"] == r["callsign"]), None)
            ok = r.get("plausible") in (True, 1, "1", "true")
            aps = [a for a in (r.get("_airports") or []) if isinstance(a, dict) and "lat" in a and "lon" in a]
            got[r["callsign"]] = pick_leg(aps, pos) if ok and pos and len(aps) >= 2 else ""
        for p in batch:
            route = got.get(p["callsign"], "")
            routes[p["callsign"]] = [route, round(now)]
            found += bool(route)
        time.sleep(2)
    for k in [k for k, v in routes.items() if now - v[1] > 86400]:
        del routes[k]
    for row in data["ac"]:
        c = routes.get(row[1])
        if c and c[0]:
            row[12] = c[0]
        elif row[12] and not c:
            row[12] = ""
    return len(want), found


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


def main():
    load_previous()
    start = time.time()
    while True:
        t0 = time.time()
        data = grab()
        if not data["ac"]:
            print("no aircraft received; not publishing an empty snapshot")
        else:
            try:
                asked, found = lookup_routes(data)
            except Exception as e:  # routes are optional
                asked, found = 0, 0
                print("routes failed:", e)
            tr = update_trails(data)
            previous.clear()
            previous.update({row[0]: row for row in data["ac"]})
            try:
                publish({"live.json": data, "trails.json": tr, "routes.json": routes})
                n_routes = sum(1 for r in data["ac"] if r[12])
                print(f"published {len(data['ac'])} aircraft, {n_routes} with routes "
                      f"(looked up {asked}, found {found}), {len(tr['tr'])} trails in {time.time() - t0:.0f}s")
            except subprocess.CalledProcessError as e:
                print("push failed:", e.stderr.decode()[-400:])
        if time.time() - start + EVERY > RUN_SECONDS:
            break
        time.sleep(max(5, EVERY - (time.time() - t0)))


if __name__ == "__main__":
    main()
