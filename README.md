# Pixel Flight Radar

A calm LED dot-matrix flight radar. Real aircraft positions from [adsb.lol](https://adsb.lol) (ODbL), refreshed about once a minute by a GitHub Action that publishes `live.json` to the `data` branch. Between updates, every plane keeps moving along its real heading and speed.

- `index.html` – the radar page (GitHub Pages)
- `config.json` – the areas the live feed covers (`[name, lat, lon]`, 250 nm each)
- `scripts/fetch.py` + `.github/workflows/live-data.yml` – the data updater
- Map: Natural Earth via world-atlas. Airports and runways: OurAirports.
