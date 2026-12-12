"""Builds the map data used by index.html from Natural Earth (public domain).

    pip install shapely
    python3 scripts/build_map.py <dir with Natural Earth .geojson files>

Source files (from github.com/nvkelso/natural-earth-vector/tree/master/geojson):
  ne_110m_land, ne_50m_land, ne_50m_lakes, ne_50m_admin_0_boundary_lines_land,
  ne_50m_admin_1_states_provinces_lines, ne_10m_land, ne_10m_minor_islands,
  ne_10m_lakes, ne_10m_admin_0_boundary_lines_land, ne_10m_populated_places_simple

Outputs
  map.json            world layers, loaded at start. Coordinates are integers in 1/100 degree,
                      rings flattened as [lon, lat, lon, lat, ...].
     l1  110m land      l5  50m land      k5  50m lakes
     b5  50m borders    s5  50m state/province lines
     c   cities  [lon, lat, population in thousands]
     t   list of detail tile keys that exist ("tx_ty")
  tiles/<tx>_<ty>.json  10m detail for one 10x10 degree tile (tx = floor((lon+180)/10)),
                      loaded on demand when zoomed in. Delta-encoded integers in 1/1000 degree:
                      each ring is [x0, y0, dx1, dy1, ...] with x0/y0 relative to the tile's
                      south-west corner.
     l  land polygons (fill, even-odd)   c  coastlines (open lines)
     k  lake polygons                    b  border lines
"""
import json, math, os, sys
from shapely.geometry import shape, box, LineString, MultiLineString, Polygon, MultiPolygon
from shapely.ops import unary_union

SRC = sys.argv[1] if len(sys.argv) > 1 else "ne"
ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..")
TILE = 10


def load(name):
    with open(os.path.join(SRC, name + ".geojson")) as f:
        return [ft for ft in json.load(f)["features"] if ft["geometry"]]


def polys(geom):
    if geom.is_empty:
        return []
    if isinstance(geom, Polygon):
        return [geom]
    if isinstance(geom, MultiPolygon):
        return list(geom.geoms)
    return [g for g in getattr(geom, "geoms", []) if isinstance(g, Polygon)]


def lines(geom):
    if geom.is_empty:
        return []
    if isinstance(geom, LineString):
        return [geom]
    if isinstance(geom, MultiLineString):
        return list(geom.geoms)
    out = []
    for g in getattr(geom, "geoms", []):
        out += lines(g)
    return out


def flat100(coords):
    out, last = [], None
    for x, y in coords:
        p = (round(x * 100), round(y * 100))
        if p != last:
            out += p
            last = p
    return out


# ---------- world layers ----------
def world_polys(name, simp=0, min_area=0):
    out = []
    for ft in load(name):
        for p in polys(shape(ft["geometry"])):
            if simp:
                p = p.simplify(simp, preserve_topology=True)
            if p.area < min_area:
                continue
            for ring in [p.exterior, *p.interiors]:
                r = flat100(ring.coords)
                if len(r) >= 8:
                    out.append(r)
    return out


def world_lines(name, simp=0, keep=lambda p: True):
    out = []
    for ft in load(name):
        if not keep(ft["properties"]):
            continue
        for l in lines(shape(ft["geometry"])):
            if simp:
                l = l.simplify(simp)
            r = flat100(l.coords)
            if len(r) >= 4:
                out.append(r)
    return out


world = {
    "l1": world_polys("ne_110m_land"),
    "l5": world_polys("ne_50m_land"),
    "k5": world_polys("ne_50m_lakes", min_area=0.15),
    "b5": world_lines("ne_50m_admin_0_boundary_lines_land"),
    "s5": world_lines("ne_50m_admin_1_states_provinces_lines", 0.02),
}

cities = []
for ft in load("ne_10m_populated_places_simple"):
    p = ft["properties"]
    pop = p.get("pop_max") or 0
    if pop >= 400000:
        cities.append([round(p["longitude"] * 100), round(p["latitude"] * 100), round(pop / 1000)])
cities.sort(key=lambda c: -c[2])
world["c"] = cities

# ---------- 10m detail tiles ----------
SIMP = 0.0025
land = [shape(ft["geometry"]) for ft in load("ne_10m_land")]
land += [shape(ft["geometry"]) for ft in load("ne_10m_minor_islands")]
land = [g.simplify(SIMP, preserve_topology=True) for g in land]
land = [g if g.is_valid else g.buffer(0) for g in land]
lakes = [shape(ft["geometry"]).simplify(SIMP, preserve_topology=True) for ft in load("ne_10m_lakes")]
lakes = [g if g.is_valid else g.buffer(0) for g in lakes if g.area > 0.0004]
borders = [shape(ft["geometry"]).simplify(SIMP) for ft in load("ne_10m_admin_0_boundary_lines_land")]

coast = []
for g in land:
    for p in polys(g):
        coast += [LineString(p.exterior.coords)] + [LineString(i.coords) for i in p.interiors]
lake_shores = []
for g in lakes:
    for p in polys(g):
        lake_shores.append(LineString(p.exterior.coords))


def enc(coords, ox, oy):
    out, lx, ly = [], None, None
    for x, y in coords:
        X, Y = round((x - ox) * 1000), round((y - oy) * 1000)
        if lx is None:
            out += [X, Y]
        elif X != lx or Y != ly:
            out += [X - lx, Y - ly]
        else:
            continue
        lx, ly = X, Y
    return out


def idx(geoms):
    from shapely.strtree import STRtree
    return STRtree(geoms), geoms


land_t, coast_t, lakes_t, shore_t, bord_t = idx(land), idx(coast), idx(lakes), idx(lake_shores), idx(borders)


def query(t, b):
    tree, geoms = t
    return [geoms[i] for i in tree.query(b)]


os.makedirs(os.path.join(ROOT, "tiles"), exist_ok=True)
for f in os.listdir(os.path.join(ROOT, "tiles")):
    os.remove(os.path.join(ROOT, "tiles", f))
keys, total = [], 0
for tx in range(360 // TILE):
    for ty in range(180 // TILE):
        ox, oy = -180 + tx * TILE, -90 + ty * TILE
        b = box(ox, oy, ox + TILE, oy + TILE)
        t = {"l": [], "c": [], "k": [], "b": []}
        for g in query(land_t, b):
            for p in polys(g.intersection(b)):
                for ring in [p.exterior, *p.interiors]:
                    r = enc(ring.coords, ox, oy)
                    if len(r) >= 6:
                        t["l"].append(r)
        if not t["l"]:
            continue
        for key, tree in (("c", coast_t), ("b", bord_t)):
            for g in query(tree, b):
                for l in lines(g.intersection(b)):
                    r = enc(l.coords, ox, oy)
                    if len(r) >= 4:
                        t[key].append(r)
        for g in query(lakes_t, b):
            for p in polys(g.intersection(b)):
                for ring in [p.exterior, *p.interiors]:
                    r = enc(ring.coords, ox, oy)
                    if len(r) >= 6:
                        t["k"].append(r)
        for g in query(shore_t, b):
            for l in lines(g.intersection(b)):
                r = enc(l.coords, ox, oy)
                if len(r) >= 4:
                    t["c"].append(r)
        k = f"{tx}_{ty}"
        keys.append(k)
        s = json.dumps(t, separators=(",", ":"))
        total += len(s)
        with open(os.path.join(ROOT, "tiles", k + ".json"), "w") as f:
            f.write(s)

world["t"] = keys
with open(os.path.join(ROOT, "map.json"), "w") as f:
    json.dump(world, f, separators=(",", ":"))
print("map.json", os.path.getsize(os.path.join(ROOT, "map.json")), "bytes;", len(keys), "tiles,", total, "bytes")
for k, v in world.items():
    print(" ", k, len(v))
