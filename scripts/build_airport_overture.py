#!/usr/bin/env python3
"""Airport diagrams with 3D buildings from Overture Maps (free, open data on AWS).

For each major airport in airports.json (index 7 == 1, with runways) this writes
apt/<IATA>.json:
    {"v": 2,
     "t": buildings, each [height_m, dx, dy, dx, dy, ...]   (terminals, hangars, cargo...)
     "a": aprons,    each [dx, dy, ...]
     "w": taxiways,  each [width_m, dx, dy, ...]   (taxilanes have width 0)
     "g": gates,     flat [dx, dy, dx, dy, ...]}
Coordinates are integer deltas in 1e-5 degrees; the first pair of every shape (and the
first gate) is relative to the airport position (row indexes 5 and 6). Airports with a
file get index 10 = 1 in airports.json.

Buildings are the non-residential ones of at least ~300 m2 within ~250 m of an apron.
Height is Overture's height, else floors x 4 m, else an estimate from the footprint.

Data: Overture Maps Foundation (ODbL for the OpenStreetMap-derived parts; see
https://docs.overturemaps.org/attribution/). Needs: pip install pyarrow shapely
Usage (from the repository root):  python3 scripts/build_airport_overture.py [IATA ...]
Each batch is cached in out/overture/ so a rerun continues where it stopped.
"""
import json, math, os, sys, time
import pyarrow.compute as pc, pyarrow.dataset as ds, pyarrow.fs as pfs
import shapely
from shapely import wkb
from shapely.strtree import STRtree

RELEASE = "2026-11-18.0"
ROOT = f"overturemaps-us-west-2/release/{RELEASE}/"
BATCH = 20
MARGIN = .02            # degrees of latitude around the runways


def fs():
    proxy = os.environ.get("HTTPS_PROXY") or os.environ.get("https_proxy")
    kw = {"anonymous": True, "region": "us-west-2"}
    if proxy:
        kw["proxy_options"] = proxy
    ca = "/root/.ccr/ca-bundle.crt"
    if os.path.exists(ca):
        kw["tls_ca_file_path"] = ca
    return pfs.S3FileSystem(**kw)


def bbox(a):
    la = [a[5]] + [r[1] for r in a[8]] + [r[4] for r in a[8]]
    lo = [a[6]] + [r[2] for r in a[8]] + [r[5] for r in a[8]]
    k = MARGIN / max(.2, math.cos(math.radians(a[5])))
    return min(la) - MARGIN, min(lo) - k, max(la) + MARGIN, max(lo) + k


def within(b):
    s, w, n, e = b
    f = pc.field
    return (f("bbox", "xmin") < e) & (f("bbox", "xmax") > w) & (f("bbox", "ymin") < n) & (f("bbox", "ymax") > s)


def enc(coords, ref):
    out, px, py = [], round(ref[1] * 1e5), round(ref[0] * 1e5)
    for lon, lat in coords:
        x, y = round(lon * 1e5), round(lat * 1e5)
        if out and x == px and y == py:
            continue
        out += [x - px, y - py]
        px, py = x, y
    return out


def rings(g):
    if g.geom_type == "Polygon":
        return [g.exterior]
    if g.geom_type == "MultiPolygon":
        return [p.exterior for p in g.geoms]
    return []


def fetch(F, grp, boxes):
    filt = None
    for a in grp:
        b = within(boxes[a[0]])
        filt = b if filt is None else filt | b
    inf = ds.dataset(ROOT + "theme=base/type=infrastructure/", filesystem=F, format="parquet")
    rows = inf.to_table(columns=["class", "geometry", "source_tags"], filter=filt & (pc.field("subtype") == "airport")).to_pylist()
    bld = ds.dataset(ROOT + "theme=buildings/type=building/", filesystem=F, format="parquet")
    brows = []
    for batch in bld.to_batches(columns=["subtype", "class", "height", "num_floors", "geometry"], filter=filt):
        for r in batch.to_pylist():
            if r["subtype"] == "residential":
                continue
            brows.append(r)
    return rows, brows


def width_m(tags):
    try:
        return max(0, min(80, int(round(float(str((tags or {}).get("width", "0")).split()[0])))))
    except ValueError:
        return 0


def build(grp, boxes, rows, brows):
    out = {a[0]: {"v": 2, "t": [], "a": [], "w": [], "g": []} for a in grp}
    owner = lambda x, y: min((a for a in grp if boxes[a[0]][0] <= y <= boxes[a[0]][2] and boxes[a[0]][1] <= x <= boxes[a[0]][3]),
                             key=lambda a: (a[5] - y) ** 2 + (a[6] - x) ** 2, default=None)
    aprons = {a[0]: [] for a in grp}
    gates = {a[0]: [] for a in grp}
    for r in rows:
        g = wkb.loads(r["geometry"])
        c = g.centroid
        a = owner(c.x, c.y)
        if not a:
            continue
        ref = (a[5], a[6])
        k = r["class"]
        if k == "apron" and g.geom_type in ("Polygon", "MultiPolygon"):
            aprons[a[0]].append(g)
            for ring in rings(g.simplify(4e-5)):
                e = enc(ring.coords, ref)
                if len(e) >= 6:
                    out[a[0]]["a"].append(e)
        elif k in ("taxiway", "taxilane") and g.geom_type in ("LineString", "MultiLineString"):
            for part in (g.geoms if g.geom_type == "MultiLineString" else [g]):
                e = enc(part.simplify(3e-5).coords, ref)
                if len(e) >= 4:
                    out[a[0]]["w"].append([width_m(dict(r["source_tags"] or {})) if k == "taxiway" else 0] + e)
        elif k == "airport_gate" and g.geom_type == "Point":
            gates[a[0]].append((g.x, g.y))
    for code, pts in gates.items():
        a = next(x for x in grp if x[0] == code)
        out[code]["g"] = enc(sorted(pts), (a[5], a[6])) if pts else []
    trees = {c: STRtree(v) for c, v in aprons.items() if v}
    near = 2.5e-3
    for r in brows:
        g = wkb.loads(r["geometry"])
        if g.geom_type not in ("Polygon", "MultiPolygon"):
            continue
        c = g.centroid
        a = owner(c.x, c.y)
        if not a or a[0] not in trees:
            continue
        cosl = math.cos(math.radians(c.y))
        m2 = g.area * (111320 ** 2) * cosl
        if m2 < 300:
            continue
        tr = trees[a[0]]
        if not len(tr.query(g.buffer(near), predicate="intersects")):
            continue
        h = r["height"] or ((r["num_floors"] or 0) * 4) or (18 if m2 > 20000 else 12 if m2 > 3000 else 7)
        for ring in rings(g.simplify(1.5e-5)):
            e = enc(ring.coords, (a[5], a[6]))
            if len(e) >= 6:
                out[a[0]]["t"].append((m2, [int(round(min(150, h)))] + e))
    for code, f in out.items():
        f["t"] = [t for _, t in sorted(f["t"], key=lambda x: -x[0])[:600]]
    return out


def main():
    apts = json.load(open("airports.json"))
    only = set(sys.argv[1:])
    major = [a for a in apts if a[8] and (a[0] in only if only else a[7] == 1)]
    major.sort(key=lambda a: (round(a[5] / 5), a[6]))
    boxes = {a[0]: bbox(a) for a in major}
    os.makedirs("out/overture", exist_ok=True)
    os.makedirs("apt", exist_ok=True)
    F = fs()
    nb = math.ceil(len(major) / BATCH)
    for i in range(nb):
        grp = major[i * BATCH:(i + 1) * BATCH]
        tag = "-".join(a[0] for a in grp)[:60]
        cache = f"out/overture/{tag}.json"
        if os.path.exists(cache):
            res = json.load(open(cache))
        else:
            t = time.time()
            for attempt in range(4):
                try:
                    rows, brows = fetch(F, grp, boxes)
                    break
                except Exception as e:
                    print("  retry", attempt + 1, str(e)[:100], flush=True)
                    time.sleep(20 * (attempt + 1))
            else:
                print(f"{i + 1}/{nb} failed, skipped", flush=True)
                continue
            res = build(grp, boxes, rows, brows)
            json.dump(res, open(cache, "w"), separators=(",", ":"))
            print(f"{i + 1}/{nb} {tag} {len(rows)} features {len(brows)} buildings scanned {time.time() - t:.0f}s", flush=True)
        for code, f in res.items():
            if f["t"] or f["w"] or f["a"]:
                open(f"apt/{code}.json", "w").write(json.dumps(f, separators=(",", ":")))
    have = {fn[:-5] for fn in os.listdir("apt") if fn.endswith(".json")}
    for a in apts:
        a[10:] = [1 if a[0] in have else 0]
    json.dump(apts, open("airports.json", "w"), separators=(",", ":"))
    size = sum(os.path.getsize("apt/" + fn) for fn in os.listdir("apt"))
    print(f"airport diagrams: {len(have)} files, {size / 1e6:.1f} MB")


if __name__ == "__main__":
    main()
