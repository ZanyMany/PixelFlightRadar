# Pixel Flight Radar

A calm LED dot-matrix flight radar for an ambient screen. Real aircraft positions come from [adsb.lol](https://adsb.lol) (ODbL), published about once a minute by a GitHub Action. Between updates every aircraft keeps moving along its last reported track and speed, for a limited time; anything not heard from for too long fades out. A simulated world of traffic is always available, and is always labelled as simulated.

## Using it

- Drag to pan, scroll or pinch to zoom, double-click / double-tap to zoom in.
- Click an aircraft for its card (callsign, operator, type, registration, reported altitude/speed/track and how old that report is). **Follow** keeps it centred.
- Click an airport for runways and current activity; pin airports from the settings panel (⚙ or `S`).
- Ambient mode (`A`) hides the controls, shows a large clock and slowly tours your pinned airports.
- Press `?` for all keyboard shortcuts.

Settings are kept in the browser's localStorage (`pixel-radar-gh`). Settings saved by earlier versions keep working; unknown or invalid values fall back to defaults.

### Flight deck

Selecting an aircraft opens a small MCDU-style panel (toggle with **Flight deck** or `D`):

- **Autopilot, as reported by the aircraft:** autopilot on/off and modes (LNAV, VNAV, ALT, APP), selected altitude and heading, IAS/Mach, wind, bank, QNH. These come from what the aircraft broadcasts (more often in Europe than in the US) via the relay's `/hex` lookup; anything not broadcast shows `----`.
- **Approach, estimated:** the runway it is lined up with, distance, height above or below a 3° path (using OurAirports field elevation and the aircraft's QNH), a track-up navigation display and a vertical profile. "ILS" is shown only when the aircraft broadcasts approach mode.
- Flight plans are not broadcast, so no waypoints are shown for real flights. Simulated flights show a simulated flight plan and modes.

The default **Flight deck** theme uses navigation-display colours: the selected flight plan and every final approach in magenta, waypoints as magenta diamonds, airports and descending traffic in cyan, climbing traffic in green and cruising traffic in white. For real flights the only diamonds are the destination and an estimated final fix (`FF` + runway) 5 nm out on the approach. Other themes (Sunset, Amber, Phosphor, Ice and the rest) are under Settings. Sunset borrows a city dusk: orange horizon coastline, blue-teal cruising traffic, gold climbs and rose approaches.

### Ground traffic

Aircraft on the ground are shown by what they are doing:

- **Parked** (under 5 kt): dim, small, no glow, no tag.
- **Taxiing** (5–35 kt): airport colour with a soft glow, a short trail, a blinking taxi light and a `TAXI 015` tag when close in.
- **Takeoff roll**: departure colour, full size, landing lights, trail and a `T/O 142` tag from further out.
- **Landing roll**: arrival colour, the same treatment and a `LAND 118` tag. Live, a fast aircraft on the ground counts as landing for 90 s after it was last seen airborne or while it is slowing down between reports, and as taking off while it is speeding up.

Low arrivals on final show their landing lights too. The aircraft card names the state.

### Quick toggles

Two buttons under the zoom controls: **✈** shows or hides aircraft (key `P`; a selected aircraft stays visible) and **▲** turns terrain on or off (key `G`). Both are also under Settings and are remembered.

### Terrain

Relief shading and contour lines (500 m down to 50 m as you zoom in), drawn per LED from the free [Terrain Tiles on AWS Open Data](https://registry.opendata.aws/terrain-tiles/), loaded for the view as you move. Higher ground glows faintly so mountain ranges read even from far out.

### Close-up airports

Zoom right in (past about 10.8) and airports turn into diagrams:

- Runways at their real width with centreline and threshold markings, from OurAirports (width, lighting, displaced thresholds).
- **Runways not in use** keep faded edge and threshold lights. **Runways in use** light up and glow: white edge lights (amber over the last 2000 ft), centreline lights going red near the end, a green threshold with wing bars, red end lights, approach lights with sequenced flashers and PAPI lights beside the touchdown zone. Live, a runway counts as in use for 20 minutes after an approach or departure on it is seen; simulated, it follows the pinned airport's configuration.
- Terminals, hangars and other airport buildings, aprons, taxiways (with centreline lights when very close) and gates, from Overture Maps (which includes OpenStreetMap), in `apt/<IATA>.json`, loaded only when you zoom in on that airport. Past zoom 12.3 buildings stand up as 3D blocks at their real height (slightly exaggerated). Only airports with a file show them.

### Feed states (top-left badge)

| Badge | Meaning |
| --- | --- |
| `LIVE · 40 S` | Live snapshots are arriving on schedule (age of the newest shown; at least 4 minutes allowed, more when the updater reports a longer cycle) |
| `DELAYED · 7 MIN` | The next snapshot is overdue (up to about 10 minutes); low and slow aircraft are hidden because their extrapolated positions would be unreliable |
| `OFFLINE · SIMULATED` | No usable live data; the map shows simulated traffic until the feed recovers (it keeps retrying with backoff) |
| `SIMULATED` | Simulated traffic chosen in settings |

## Files

- `index.html` – the whole radar page (GitHub Pages, no build step)
- `config.json` – areas the live feed covers (`[name, lat, lon]`, 250 nm radius each)
- `map.json` – world base map (Natural Earth 110m/50m land, lakes, borders, state lines, cities)
- `tiles/` – 10°×10° Natural Earth 10m detail tiles, loaded on demand when zoomed in
- `scripts/build_map.py` – rebuilds `map.json` and `tiles/` from Natural Earth GeoJSON
- `scripts/add_elevations.py` – adds OurAirports field elevations to `airports.json`
- `scripts/fetch.py` + `.github/workflows/live-data.yml` – the live data updater
- `relay/` – optional Cloudflare Worker for seconds-old positions in view

## Live relay (optional)

For positions only seconds old in the area you're looking at, set up the free Cloudflare Worker in [`relay/`](relay/README.md) and add its address to `config.json` as `"relay"`. The page then polls it every 5 seconds for every aircraft around the view (adsb.lol, falling back to adsb.fi), and uses the snapshot below for everywhere else. Browsers can't call those APIs directly because they don't send CORS headers.

## Live data pipeline

The workflow runs `scripts/fetch.py` for about 29 minutes per job, polling every coverage area each minute, split between the adsb.lol and adsb.fi APIs in parallel (about 40 s for all 38 areas), and each job queues the next one when it finishes (jobs queue rather than overlap). A 10-minute schedule restarts the chain if it ever breaks; GitHub's scheduler alone is not reliable enough, as it can go hours without firing. Each cycle it writes to the `data` branch:

- `live.json` – `{"v":2,"now","every","ac":[...]}`, one row per aircraft:
  `[hex, callsign, type, registration, lat, lon, alt_ft (-1 = on ground), ground_speed_kt, track, vertical_rate_fpm, position_time, category, route, emergency]`
- `trails.json` – the last ~20 minutes of reported positions per aircraft (delta-encoded), used for trails.

The page reads these files through GitHub's API, because raw.githubusercontent.com caches them for up to 5 minutes. Unchanged files cost nothing against the API's limit of 60 requests an hour per visitor; if that limit is reached, the page falls back to the raw URL for 15 minutes.

Being rate limited (HTTP 429) slows polling down instead of retrying immediately; areas that fail in a cycle carry over their aircraft only if those positions are still recent. An empty snapshot is never published.

**Routes** (`"LHR-JFK"`) come from the community [VRS standing data](https://github.com/vradarserver/standing-data) callsign database. They are often wrong, so one is shown only when the aircraft's position and track fit that route's great circle; otherwise the route is left empty and the page draws none. The page always labels routes as coming from that database.

Publishing only happens from `main` (or with `PUBLISH=1`); runs on other branches are dry runs that write to `out/`. `python3 scripts/fetch.py` with `PUBLISH=0` does a local dry run, and the page served from `localhost` reads `out/`.

Note: GitHub disables scheduled workflows after 60 days without repository activity; re-enable it from the Actions tab if live data stops.

## Airport detail

`scripts/build_airport_detail.py airports.csv runways.csv --runways-only` adds the OurAirports runway details to `airports.json`. `scripts/build_airport_overture.py [IATA ...]` builds `apt/<IATA>.json` for the major airports (or the ones named) from Overture Maps on AWS: aprons, taxiways, gates and buildings with heights. It needs `pip install pyarrow shapely`, takes a couple of hours for all of them and caches each batch in `out/overture/`.

## Rebuilding the map

Download these Natural Earth GeoJSON files into one folder: `ne_110m_land`, `ne_50m_land`, `ne_50m_lakes`, `ne_50m_admin_0_boundary_lines_land`, `ne_50m_admin_1_states_provinces_lines`, `ne_10m_land`, `ne_10m_minor_islands`, `ne_10m_lakes`, `ne_10m_admin_0_boundary_lines_land`, `ne_10m_populated_places_simple`, then run `python3 scripts/build_map.py <folder>` (needs `shapely`).

## Credits

Aircraft data: [adsb.lol](https://adsb.lol) (ODbL) and [adsb.fi](https://adsb.fi). Routes: [Virtual Radar Server standing data](https://github.com/vradarserver/standing-data). Map: [Natural Earth](https://www.naturalearthdata.com) (public domain). Airports and runways: [OurAirports](https://ourairports.com) (public domain). Airport diagrams and buildings: [Overture Maps Foundation](https://overturemaps.org) (ODbL), including © [OpenStreetMap](https://www.openstreetmap.org/copyright) contributors. Terrain: [Terrain Tiles](https://registry.opendata.aws/terrain-tiles/) (Mapzen; SRTM, GMTED2010, ETOPO1 and other sources).

## Flight Tracker (tracker.html)

A plain, practical live map alongside the LED radar: open `tracker.html` (linked from the
radar's settings). It uses the same free relay and data, and has no premium tiers.

- **Filters:** callsign, airline (ICAO prefix), aircraft type, registration and squawk (comma
  lists, `*` wildcards); route From/To (IATA); altitude and speed ranges; climbing, level or
  descending; airborne or on ground; category (airliners, heavy, regional, light, helicopters,
  gliders, drones, ground vehicles); military only or no military; emergencies only; and
  aircraft within N nm of an airport (click an airport on the map). Non-matching aircraft can be
  hidden or dimmed. Filters are remembered, and **Copy link** shares the view and the filters.
- **List** of the matching aircraft in view, sortable by any column.
- **Aircraft panel:** everything the aircraft broadcasts (altitude, speeds, squawk, selected
  altitude and heading, QNH, wind, temperature when sent), its trail, and its route with a
  dashed great-circle line to the destination when the route is known.
- Colour by altitude or category, labels off/callsign/+altitude, trails for all, and dark,
  light, street or satellite maps (CARTO, OpenStreetMap, Esri).

Routes come from the VRS standing-data callsign database through the minute-by-minute
snapshot, and are only kept when they agree with the aircraft's position. Aircraft without
a known route never match a From/To filter.

Keyboard: `F` filters, `L` list, `/` search, `Esc` deselect.
