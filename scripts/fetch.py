"""Pulls live aircraft positions from adsb.lol and publishes them to the `data` branch.

Runs in a loop for RUN_SECONDS so the map gets a fresh snapshot about every minute.
"""
import json, os, subprocess, time, urllib.request

RUN_SECONDS = int(os.environ.get("RUN_SECONDS", "540"))
EVERY = int(os.environ.get("EVERY", "60"))
REPO = os.environ.get("GITHUB_REPOSITORY", "")
TOKEN = os.environ.get("GITHUB_TOKEN", "")
UA = {"User-Agent": f"PixelFlightRadar (github.com/{REPO})"}

cfg = json.load(open("config.json"))
radius = min(250, int(cfg.get("radius_nm", 250)))


def grab():
    planes, newest = {}, 0
    for name, lat, lon in cfg["points"]:
        url = f"https://api.adsb.lol/v2/point/{lat}/{lon}/{radius}"
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=25) as r:
                d = json.load(r)
        except Exception as e:
            print(f"{name}: {e}")
            continue
        now = d.get("now", time.time() * 1000) / 1000
        newest = max(newest, now)
        for a in d.get("ac", []):
            if "lat" not in a or "lon" not in a:
                continue
            seen = a.get("seen_pos", 0) or 0
            if seen > 120:
                continue
            ts = round(now - seen, 1)
            h = a["hex"]
            if h in planes and planes[h][10] >= ts:
                continue
            alt = a.get("alt_baro")
            planes[h] = [
                h,
                (a.get("flight") or "").strip(),
                a.get("t", ""),
                a.get("r", ""),
                round(a["lat"], 4),
                round(a["lon"], 4),
                -1 if alt == "ground" else int(alt or 0),
                round(a.get("gs", 0) or 0),
                round(a.get("track", a.get("true_heading", 0)) or 0),
                int(a.get("baro_rate", a.get("geom_rate", 0)) or 0),
                ts,
            ]
        time.sleep(0.4)
    return {"now": round(newest or time.time(), 1), "ac": list(planes.values())}


def publish(data):
    os.makedirs("out", exist_ok=True)
    with open("out/live.json", "w") as f:
        json.dump(data, f, separators=(",", ":"))
    if not TOKEN:
        print("No token; wrote out/live.json only")
        return
    remote = f"https://x-access-token:{TOKEN}@github.com/{REPO}.git"
    run = lambda *c: subprocess.run(c, cwd="out", check=True, capture_output=True)
    if not os.path.isdir("out/.git"):
        run("git", "init", "-q", "-b", "data")
        run("git", "config", "user.name", "radar-bot")
        run("git", "config", "user.email", "radar-bot@users.noreply.github.com")
    run("git", "add", "live.json")
    run("git", "commit", "-q", "--amend" if os.path.exists("out/.git/refs/heads/data") else "--allow-empty", "-m", "live flight data")
    run("git", "push", "-q", "-f", remote, "data")


start = time.time()
while True:
    t0 = time.time()
    data = grab()
    try:
        publish(data)
        print(f"published {len(data['ac'])} aircraft")
    except subprocess.CalledProcessError as e:
        print("push failed:", e.stderr.decode()[-400:])
    if time.time() - start + EVERY > RUN_SECONDS:
        break
    time.sleep(max(5, EVERY - (time.time() - t0)))
