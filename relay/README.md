# Live relay (optional, free)

Without a relay, the radar's live positions come from the snapshot a GitHub Action publishes
about once a minute. With a relay, the page also asks for every aircraft around the area on
screen every 5 seconds, so what you're looking at moves on real, seconds-old positions:
approaches, landings and departures play out as they happen.

The relay exists because adsb.lol and adsb.fi don't send the CORS header that lets a web page
read them directly. `worker.js` is a tiny Cloudflare Worker that forwards one endpoint, trims
the answer to what the page uses (about 90 bytes per aircraft) and caches it for 4 seconds.
It needs no API key. Cloudflare's free plan allows 100,000 requests a day; one screen polling
non-stop uses about 17,000.

## Set up (about 5 minutes)

1. Create a free account at <https://dash.cloudflare.com/sign-up>.
2. In the dashboard open **Workers & Pages** and click **Create application**. You don't need
   to connect GitHub: choose **Start with Hello World!**, name it (e.g. `radar-relay`) and click
   **Deploy**.
3. Click **Edit code** (or **Continue to project → Edit code**), replace everything with the
   contents of `relay/worker.js`, and click **Deploy** again.
4. Copy the Worker's address, e.g. `https://radar-relay.<your-name>.workers.dev`.
   Opening `<address>/point/51.47/-0.45/30` in a browser should show aircraft near Heathrow.
5. Tell the page about it, either way:
   - for everyone who opens the site: put it in `config.json` as `"relay": "https://…workers.dev"`
     and push to `main`;
   - just for one browser: open the radar once with `?relay=https://…workers.dev` added to the
     address (it's remembered; `?relay=` with nothing after it forgets it).

## Updating

When `worker.js` changes (version 2.2.0 added the `/hex/<id>` lookup the flight-deck panel uses
for autopilot values), open the Worker in the Cloudflare dashboard, click **Edit code**, replace
everything with the new `relay/worker.js` and click **Deploy**. The address stays the same.

The Traffic tab in Settings shows whether the relay is answering. If it stops, the page falls
back to the snapshot on its own.
