#!/usr/bin/env python3
"""Adds runway details and airport diagrams (terminals, aprons, taxiways).

1. Runway details from OurAirports (public domain): width, lighting, displaced
   thresholds and a soft-surface flag, appended to each runway row of
   airports.json: [id1, lat1, lon1, id2, lat2, lon2, length_ft, width_ft, lit,
   displaced1_ft, displaced2_ft, soft].
2. Airport diagrams from OpenStreetMap (ODbL, (c) OpenStreetMap contributors)
   via a public Overpass server, for the major airports (field 7 == 1). One file
   per airport, apt/<IATA>.json, loaded by the page only when zoomed in:
     {"t": terminals, "a": aprons, "w": taxiways}
   Each shape is a flat list of integer deltas in 1e-5 degrees, the first pair
   relative to the airport position (row indexes 5 and 6). Taxiways start with their
   width in metres (0 when not tagged). Airports with a file get index 10 = 1.

Usage (from the repository root):
    curl -O https://raw.githubusercontent.com/davidmegginson/ourairports-data/main/airports.csv
    curl -O https://raw.githubusercontent.com/davidmegginson/ourairports-data/main/runways.csv
    python3 scripts/build_airport_detail.py airports.csv runways.csv [--runways-only]
Raw Overpass answers are cached in out/overpass/ so a rerun fetches only what is missing.
"""
import csv, json, math, os, sys, time, urllib.parse, urllib.request

SERVERS = ["https://overpass.kumi.systems/api/interpreter", "https://overpass.private.coffee/api/interpreter"]
BATCH = 4           # airports per Overpass request (small: busy public servers time out on big ones)
PAUSE = 2.0         # seconds between requests: these are shared volunteer servers
SOFT = ("GRS", "GRASS", "TURF", "DIRT", "GRAVEL", "GRVL", "SAND", "SOIL", "CLAY", "SNOW", "ICE", "WATER", "GRE", "GRV")


def runway_details(apts, ap_csv, rw_csv):
    ident = {}
    for r in csv.DictReader(open(ap_csv, encoding="utf-8")):
        if r["iata_code"]:
            ident.setdefault(r["iata_code"], []).append((r["ident"], float(r["latitude_deg"] or 0), float(r["longitude_deg"] or 0)))
    rws = {}
    for r in csv.DictReader(open(rw_csv, encoding="utf-8")):
        if r["closed"] == "1":
            continue
        rws.setdefault(r["airport_ident"], []).append(r)
    num = lambda v: int(round(float(v))) if v not in ("", None) else 0
    hit = tot = 0
    for a in apts:
        cands = [i for i, la, lo in ident.get(a[0], []) if abs(la - a[5]) < .2 and abs(lo - a[6]) < .2]
        rows = rws.get(cands[0], []) if cands else []
        for rw in a[8]:
            tot += 1
            rw[:] = rw[:7]
            m = next((r for r in rows if {r["le_ident"], r["he_ident"]} == {rw[0], rw[3]}), None)
            if not m:
                rw += [0, 0, 0, 0, 0]
                continue
            hit += 1
            le_first = m["le_ident"] == rw[0]
            d1, d2 = num(m["le_displaced_threshold_ft"]), num(m["he_displaced_threshold_ft"])
            if not le_first:
                d1, d2 = d2, d1
            soft = 1 if any(s in (m["surface"] or "").upper() for s in SOFT) else 0
            rw += [num(m["width_ft"]), 1 if m["lighted"] == "1" else 0, d1, d2, soft]
    print(f"runway details: {hit}/{tot} matched")


def bbox(a):
    pts = [(a[5], a[6])] + [(r[1], r[2]) for r in a[8]] + [(r[4], r[5]) for r in a[8]]
    la = [p[0] for p in pts]; lo = [p[1] for p in pts]
    m = .02
    return min(la) - m, min(lo) - m / max(.2, math.cos(math.radians(a[5]))), max(la) + m, max(lo) + m / max(.2, math.cos(math.radians(a[5])))


def overpass(q, cache):
    if os.path.exists(cache):
        return json.load(open(cache))
    body = urllib.parse.urlencode({"data": q}).encode()
    for attempt in range(40):
        url = SERVERS[attempt % len(SERVERS)]
        try:
            req = urllib.request.Request(url, data=body, headers={"User-Agent": "pixel-flight-radar-build/1.0"})
            with urllib.request.urlopen(req, timeout=200) as r:
                d = json.loads(r.read())   # an error page (HTML) fails here and is retried
            if "runtime error" in d.get("remark", ""):
                raise ValueError(d["remark"][:120])
            json.dump(d, open(cache, "w"))
            time.sleep(PAUSE)
            return d
        except Exception as e:
            print("  retry", attempt + 1, str(e)[:80])
            time.sleep(4 + attempt)
    return None


def simplify(pts, tol):
    if len(pts) < 3:
        return pts
    a, b = pts[0], pts[-1]
    dx, dy = b[0] - a[0], b[1] - a[1]
    L = math.hypot(dx, dy)
    best, bi = -1, 0
    for i in range(1, len(pts) - 1):
        p = pts[i]
        d = abs(dy * (p[0] - a[0]) - dx * (p[1] - a[1])) / L if L else math.hypot(p[0] - a[0], p[1] - a[1])
        if d > best:
            best, bi = d, i
    if best <= tol:
        return [a, b]
    return simplify(pts[:bi + 1], tol)[:-1] + simplify(pts[bi:], tol)


def enc(pts, ref):
    out, px, py = [], round(ref[1] * 1e5), round(ref[0] * 1e5)   # ref is (lat, lon); x is longitude
    for la, lo in pts:
        x, y = round(lo * 1e5), round(la * 1e5)
        out += [x - px, y - py]
        px, py = x, y
    return out


def width_m(tags):
    try:
        return max(0, min(80, int(round(float(tags.get("width", "0").split()[0])))))
    except ValueError:
        return 0


def main():
    if len(sys.argv) < 3:
        sys.exit(__doc__)
    apts = json.load(open("airports.json"))
    runway_details(apts, sys.argv[1], sys.argv[2])
    if "--runways-only" in sys.argv:   # keep whatever diagrams are already in apt/
        for a in apts:
            a[10:] = [1 if os.path.exists(f"apt/{a[0]}.json") else 0]
        json.dump(apts, open("airports.json", "w"), separators=(",", ":"))
        return
    os.makedirs("out/overpass", exist_ok=True)
    os.makedirs("apt", exist_ok=True)
    major = sorted([a for a in apts if a[7] == 1 and a[8]], key=lambda a: (round(a[5] / 10), a[6]))
    feats = {a[0]: {"t": [], "a": [], "w": []} for a in major}
    boxes = {a[0]: bbox(a) for a in major}
    for i in range(0, len(major), BATCH):
        grp = major[i:i + BATCH]
        parts = []
        for a in grp:
            s, w, n, e = boxes[a[0]]
            bb = f"({s:.4f},{w:.4f},{n:.4f},{e:.4f})"
            parts.append(f'way["aeroway"~"^(terminal|taxiway|apron)$"]{bb};relation["aeroway"~"^(terminal|apron)$"]{bb};')
        q = "[out:json][timeout:180];(" + "".join(parts) + ");out geom qt;"
        print(f"{i // BATCH + 1}/{math.ceil(len(major) / BATCH)}", " ".join(a[0] for a in grp), flush=True)
        d = overpass(q, f"out/overpass/{i // BATCH:04d}.json")
        if not d:
            print("  failed, skipped")
            continue
        seen = set()
        for el in d.get("elements", []):
            key = (el["type"], el["id"])
            if key in seen:
                continue
            seen.add(key)
            kind = el.get("tags", {}).get("aeroway")
            rings = []
            if el["type"] == "way" and el.get("geometry"):
                rings = [[(g["lat"], g["lon"]) for g in el["geometry"]]]
            elif el["type"] == "relation":
                rings = [[(g["lat"], g["lon"]) for g in m["geometry"]] for m in el.get("members", []) if m.get("role") == "outer" and m.get("geometry")]
            for ring in rings:
                if len(ring) < 2:
                    continue
                cla = sum(p[0] for p in ring) / len(ring); clo = sum(p[1] for p in ring) / len(ring)
                own = min((a for a in grp if boxes[a[0]][0] <= cla <= boxes[a[0]][2] and boxes[a[0]][1] <= clo <= boxes[a[0]][3]),
                          key=lambda a: (a[5] - cla) ** 2 + (a[6] - clo) ** 2, default=None)
                if not own:
                    continue
                f = feats[own[0]]
                if kind == "taxiway":
                    pts = simplify(ring, 3e-5)
                    f["w"].append([width_m(el.get("tags", {}))] + enc(pts, (own[5], own[6])))
                elif kind in ("terminal", "apron"):
                    pts = simplify(ring, 2e-5 if kind == "terminal" else 4e-5)
                    if len(pts) >= 3:
                        f["t" if kind == "terminal" else "a"].append(enc(pts, (own[5], own[6])))
    n = size = 0
    for a in apts:
        a[10:] = []
        f = feats.get(a[0])
        has = bool(f and (f["t"] or f["w"]))
        if not has and os.path.exists(f"apt/{a[0]}.json"):   # a batch that failed keeps the earlier diagram
            a.append(1)
            continue
        if has:
            s = json.dumps(f, separators=(",", ":"))
            open(f"apt/{a[0]}.json", "w").write(s)
            n += 1; size += len(s)
        a.append(1 if has else 0)
    json.dump(apts, open("airports.json", "w"), separators=(",", ":"))
    print(f"airport diagrams: {n} files, {size / 1e6:.1f} MB")


if __name__ == "__main__":
    main()
