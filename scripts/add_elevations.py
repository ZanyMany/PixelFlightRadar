"""Adds each airport's field elevation (feet) to airports.json, as the 10th field of every row.

    curl -O https://raw.githubusercontent.com/davidmegginson/ourairports-data/main/airports.csv
    python3 scripts/add_elevations.py airports.csv

Elevations come from OurAirports (public domain), matched by IATA code and checked against the
airport's position. The page uses them to estimate how far an arriving aircraft is above or
below the normal 3 degree glide path. Airports without a match keep no elevation (null).
"""
import csv, json, math, os, sys

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..")
src = sys.argv[1] if len(sys.argv) > 1 else "airports.csv"
by_iata = {}
with open(src, newline="", encoding="utf-8") as f:
    for r in csv.DictReader(f):
        if r["iata_code"] and r["elevation_ft"]:
            by_iata.setdefault(r["iata_code"], []).append(r)

path = os.path.join(ROOT, "airports.json")
aps = json.load(open(path))
hit = 0
for a in aps:
    del a[9:]
    elev = None
    for r in by_iata.get(a[0], []):
        # the same code can be reused; accept only the airport within ~10 nm of ours
        if math.hypot(float(r["latitude_deg"]) - a[5], (float(r["longitude_deg"]) - a[6]) * math.cos(math.radians(a[5]))) < 0.17:
            elev = int(round(float(r["elevation_ft"])))
            break
    while len(a) < 9:
        a.append([])
    a.append(elev)
    hit += elev is not None
json.dump(aps, open(path, "w"), separators=(",", ":"))
print(f"elevations for {hit} of {len(aps)} airports")
