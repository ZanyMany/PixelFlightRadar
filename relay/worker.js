// Pixel Flight Radar live relay: a Cloudflare Worker (free plan) that lets the radar page read
// fresh aircraft positions for the area on screen. adsb.lol and adsb.fi don't send the CORS
// header a browser needs, so the page can't call them directly; this relays one endpoint,
// compacts the answer to the rows the page uses, and caches it for a few seconds so several
// viewers of the same area share one upstream request. No API key is involved.
//
//   GET /point/<lat>/<lon>/<radius_nm>   radius 5–250 nm
//   -> {"now": <unix s>, "src": "adsb.lol", "ac": [[hex, callsign, type, reg, lat, lon,
//        alt_ft (-1 = ground), gs_kt, track, vrate_fpm, position_time, category, "", emergency,
//        squawk, flags], ...]}   flags: 1 military, 2 position from MLAT, 4 from TIS-B
//
//   GET /hex/<icao hex>   everything one aircraft broadcasts that the flight-deck panel shows:
//   {"now", "src", "a": {hex, flight, t, r, lat, lon, alt_baro, alt_geom, gs, ias, tas, mach,
//    track, true_heading, mag_heading, baro_rate, geom_rate, roll, nav_modes, nav_altitude_mcp,
//    nav_altitude_fms, nav_heading, nav_qnh, wd, ws, oat, squawk, category, emergency, seen_pos}}
//   ("a" is null when the aircraft isn't currently heard)
//
// Deploy: see relay/README.md.

const CACHE_SECONDS = 4;
const UPSTREAMS = [
  { src: "adsb.lol", url: (la, lo, r) => `https://api.adsb.lol/v2/point/${la}/${lo}/${r}` },
  { src: "adsb.fi", url: (la, lo, r) => `https://opendata.adsb.fi/api/v2/lat/${la}/lon/${lo}/dist/${r}` },
];
const HEX_UPSTREAMS = [
  { src: "adsb.lol", url: (h) => `https://api.adsb.lol/v2/hex/${h}` },
  { src: "adsb.fi", url: (h) => `https://opendata.adsb.fi/api/v2/hex/${h}` },
];
const NAV_FIELDS = ["hex", "flight", "t", "r", "lat", "lon", "alt_baro", "alt_geom", "gs", "ias", "tas", "mach",
  "track", "true_heading", "mag_heading", "baro_rate", "geom_rate", "roll", "nav_modes", "nav_altitude_mcp",
  "nav_altitude_fms", "nav_heading", "nav_qnh", "wd", "ws", "oat", "squawk", "category", "emergency", "seen_pos", "dbFlags"];
const CORS = { "Access-Control-Allow-Origin": "*", "Access-Control-Allow-Methods": "GET, OPTIONS" };

function compact(data, src) {
  const now = (data.now > 1e11 ? data.now / 1000 : data.now) || Date.now() / 1000;
  const rows = [];
  for (const a of data.ac || data.aircraft || []) {
    if (typeof a.lat !== "number" || typeof a.lon !== "number" || !a.hex) continue;
    const seen = a.seen_pos ?? a.seen ?? 0;
    if (seen > 60) continue;
    const ground = a.alt_baro === "ground";
    const alt = ground ? -1 : Math.round(a.alt_baro ?? a.alt_geom ?? 0);
    const r = (x, n) => (typeof x === "number" ? +x.toFixed(n) : 0);
    rows.push([
      a.hex.replace("~", ""), (a.flight || "").trim(), a.t || "", a.r || "",
      r(a.lat, 5), r(a.lon, 5), alt, r(a.gs, 0), r(a.track ?? a.true_heading, 1),
      Math.round(a.baro_rate ?? a.geom_rate ?? 0), +(now - seen).toFixed(1), a.category || "", "",
      a.emergency && a.emergency !== "none" ? a.emergency : "",
      a.squawk || "",
      ((a.dbFlags & 1) ? 1 : 0) | (a.mlat && a.mlat.includes("lat") ? 2 : 0) | (a.tisb && a.tisb.includes("lat") ? 4 : 0),
    ]);
  }
  return JSON.stringify({ now: +now.toFixed(1), src, ac: rows });
}

export default {
  async fetch(req, env, ctx) {
    if (req.method === "OPTIONS") return new Response(null, { headers: CORS });
    const hx = new URL(req.url).pathname.match(/^\/hex\/([0-9a-fA-F]{6})$/);
    if (hx) return hexLookup(hx[1].toLowerCase(), ctx);
    const m = new URL(req.url).pathname.match(/^\/point\/(-?\d+(?:\.\d+)?)\/(-?\d+(?:\.\d+)?)\/(\d+(?:\.\d+)?)$/);
    if (!m) return new Response("usage: /point/<lat>/<lon>/<radius_nm>", { status: 400, headers: CORS });
    // round the request so nearby views share a cache entry
    const la = (Math.round(+m[1] * 10) / 10).toFixed(1), lo = (Math.round(+m[2] * 10) / 10).toFixed(1);
    const rad = Math.min(250, Math.max(5, Math.ceil(+m[3] / 10) * 10));
    if (Math.abs(+la) > 90 || Math.abs(+lo) > 180) return new Response("bad position", { status: 400, headers: CORS });

    const cache = caches.default, key = new Request(`https://relay.cache/${la}/${lo}/${rad}`);
    const hit = await cache.match(key);
    const headers = { ...CORS, "Content-Type": "application/json", "Cache-Control": "no-store" };
    if (hit) return new Response(hit.body, { headers: { ...headers, "X-Relay-Cache": "hit" } });

    // both free feeds sometimes turn a request away for a moment: go round them twice
    for (const { src, url } of [...UPSTREAMS, ...UPSTREAMS]) {
      try {
        const res = await fetch(url(la, lo, rad), { headers: { "User-Agent": "pixel-flight-radar-relay" } });
        if (!res.ok) continue;
        const body = compact(await res.json(), src);
        ctx.waitUntil(cache.put(key, new Response(body, { headers: { "Cache-Control": `max-age=${CACHE_SECONDS}` } })));
        return new Response(body, { headers });
      } catch (e) { /* try the next source */ }
    }
    return new Response('{"error":"no live source answered"}', { status: 502, headers });
  },
};

// one aircraft, every navigation field it broadcasts; cached 2 s
async function hexLookup(h, ctx) {
  const headers = { ...CORS, "Content-Type": "application/json", "Cache-Control": "no-store" };
  const cache = caches.default, key = new Request(`https://relay.cache/hex/${h}`);
  const hit = await cache.match(key);
  if (hit) return new Response(hit.body, { headers });
  for (const { src, url } of HEX_UPSTREAMS) {
    try {
      const res = await fetch(url(h), { headers: { "User-Agent": "pixel-flight-radar-relay" } });
      if (!res.ok) continue;
      const d = await res.json();
      const a = (d.ac || d.aircraft || []).find((x) => typeof x.lat === "number");
      const now = (d.now > 1e11 ? d.now / 1000 : d.now) || Date.now() / 1000;
      const out = a ? Object.fromEntries(NAV_FIELDS.filter((k) => a[k] !== undefined).map((k) => [k, a[k]])) : null;
      const body = JSON.stringify({ now: +now.toFixed(1), src, a: out });
      ctx.waitUntil(cache.put(key, new Response(body, { headers: { "Cache-Control": "max-age=2" } })));
      return new Response(body, { headers });
    } catch (e) { /* try the next source */ }
  }
  return new Response('{"error":"no live source answered"}', { status: 502, headers });
}
