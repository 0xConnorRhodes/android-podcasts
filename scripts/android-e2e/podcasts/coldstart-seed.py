#!/usr/bin/env python3
"""Real-shaped Podcasts library seed for the cold-start interaction bench
(99-cold-start-bench.sh): 13 subscriptions, ~4,600 episode states (~800
finished), feed caches sized like real RSS archives (the biggest 2.2 MB), a
3-entry queue, and a last-played pointer WITH its mini-player card — what
v303 writes on every load/position save, and what a phone that has listened
since the update carries.

Two trees come out:
  OUT/app/      the app's private data (shared_prefs/, files/feeds/*.json,
                files/covers/*.png) — copied in via run-as before the first
                process reads its prefs
  OUT/fixture/  what the loopback http server serves: feeds/<slug>.xml (the
                same episodes as RSS) and audio/last.wav

Every subscription's feedUrl points at the loopback fixture, so the periodic
RefreshWorker (whose first run fires at the first launch with connectivity)
re-fetches THIS data instead of the real feeds — the real GUIDs would make
the last-played pointer read UNRESTORABLE and clear it mid-bench. Covers are
file:// URIs into the app's own files dir (the RSS parser rewrites http://
cover URLs to https://, which the plain http fixture cannot serve). The
last-played episode streams from the fixture over loopback.

Usage: coldstart-seed.py OUT_DIR APP_FILES_URL BASE_URL
Prints the last-played episode's title and its position in ms (the scenario
reads both back for its assertions).
"""
import json
import os
import random
import shutil
import struct
import sys
import zlib
from xml.sax.saxutils import escape

OUT, APP_FILES_URL, BASE_URL = sys.argv[1], sys.argv[2], sys.argv[3]

# slug -> (title, feedUrl, source, episode count); titles/URLs/counts from
# a realistic large-library profile.
SUBS = [
    ("feeds_megaphone_fm-ledger0001", "The Daily Ledger", 2142),
    ("world_in_motion", "World in Motion", 1179),
    ("kernel_radio", "Kernel Radio", 685),
    ("tabletop_hours", "Tabletop Hours", 225),
    ("coin_weekly", "Coin Weekly", 125),
    ("screen_time", "Screen Time", 109),
    ("desk_power_users", "Desk Power Users", 65),
    ("strategy_notes", "Strategy Notes", 40),
    ("sidetrack", "The Sidetrack", 25),
    ("sharp_notes", "Sharp Notes", 23),
    ("breaking_build", "Breaking Build", 12),
    ("accidental_desk_podcast", "Accidental Desk Podcast", 6),
    ("fabric", "Fabric", 5),
]
# Worst case for the restore: the last-played episode lives in the biggest
# feed cache, so the play press waits on that file's parse.
LAST_SLUG, LAST_INDEX = "feeds_megaphone_fm-ledger0001", 2141
LAST_TITLE = "The Daily Ledger 2142: Cold Start Bench"
LAST_POSITION_MS = 1_234_567  # 20:34 — the card's and the state's position
LAST_DURATION_MS = 3_600_000
# Up Next: three unfinished episodes of a mid-size feed, also on the fixture
# (a play press that ever lands on a queue entry streams too, so one failed
# run cannot cascade into "unresolvable host" failures for the rest).
QUEUE = ("kernel_radio", (684, 683, 682))

WORDS = ["chip", "supply chain", "regulation", "open source", "kernel", "privacy",
         "antitrust", "AI model", "battery", "display", "carrier", "startup",
         "monopoly", "platform", "subscription", "hardware", "tariff", "elections",
         "geopolitics", "bitcoin", "mining", "grid", "energy", "navy", "sanctions"]
random.seed(20261124)


def ep_title(i, show):
    return f"{show} {i + 1}: {random.choice(WORDS).title()} and the {random.choice(WORDS).title()}"


def notes(i, show):
    p1 = f"<p>This week on {show}: a long look at {random.choice(WORDS)} and what the latest {random.choice(WORDS)} news means for the next year. We dig into the numbers, the incentives, and the people involved.</p>"
    p2 = "".join(f"<p>Segment {k}: {random.choice(WORDS).title()} vs {random.choice(WORDS).title()}. Listener questions answered at the end, plus a correction from last week's episode about {random.choice(WORDS)}.</p>" for k in range(1, 4))
    p3 = f"<p>Shownotes courtesy of the feed. Links: {random.choice(WORDS)} article, {random.choice(WORDS)} paper, and the usual merch store. Sponsored by nobody.</p>"
    return p1 + p2 + p3


def guid_for(slug, i):
    # URL-shaped guids like most RSS feeds carry (length matters: they are
    # repeated through the states blob and every feed cache)
    return f"https://example.org/{slug}/episodes/{i + 1}"


def png(path, rgb):
    """Tiny solid-color PNG (no PIL on the build hosts)."""
    w = h = 64
    raw = b"".join(b"\x00" + bytes(rgb) * w for _ in range(h))

    def chunk(typ, data):
        c = struct.pack(">I", len(data)) + typ + data
        return c + struct.pack(">I", zlib.crc32(typ + data) & 0xFFFFFFFF)
    with open(path, "wb") as f:
        f.write(b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0))
                + chunk(b"IDAT", zlib.compress(raw)) + chunk(b"IEND", b""))


def wav(path, seconds):
    """Square-wave tone long enough to hold the saved position (20:34) with
    room to play: 8 kHz mono 16-bit, so 30 minutes stay ~29 MB raw."""
    rate = 8000
    frames = bytearray()
    for i in range(rate * seconds):
        frames += struct.pack("<h", 9000 if (i * 440 // rate) % 2 else -9000)
    with open(path, "wb") as f:
        f.write(b"RIFF" + struct.pack("<I", 36 + len(frames)) + b"WAVEfmt "
                + struct.pack("<IHHIIHH", 16, 1, 1, rate, rate * 2, 2, 16)
                + b"data" + struct.pack("<I", len(frames)) + frames)


app = os.path.join(OUT, "app")
sp = os.path.join(app, "shared_prefs")
fp = os.path.join(app, "files", "feeds")
cov = os.path.join(app, "files", "covers")
fix = os.path.join(OUT, "fixture")
xfeeds = os.path.join(fix, "feeds")
xaudio = os.path.join(fix, "audio")
shutil.rmtree(OUT, ignore_errors=True)
for d in (sp, fp, cov, xfeeds, xaudio):
    os.makedirs(d)


def pref(name, key, value):
    with open(os.path.join(sp, name + ".xml"), "w") as f:
        f.write("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n")
        f.write(f"    <string name=\"{key}\">{escape(value)}</string>\n")
        f.write("</map>\n")


subs_list, states, feeds = [], [], []
for slug, title, n in SUBS:
    feed_url = f"{BASE_URL}/feeds/{slug}.xml"
    qslug, qidx = QUEUE
    subs_list.append({
        "slug": slug, "title": title, "feedUrl": feed_url, "source": "rss",
        "autoDownload": False, "filterText": "", "filterMode": "show",
        "filterField": "title", "skipFirstSec": 0, "skipLastSec": 0,
        "addedAt": "2026-01-15T10:00:00Z", "updatedAt": "2026-11-20T09:00:00Z",
        "deleted": False, "archived": False, "newHiddenGuids": [],
    })
    png(os.path.join(cov, slug + ".png"), (random.randint(40, 200), random.randint(40, 200), random.randint(40, 200)))
    cover = f"{APP_FILES_URL}/covers/{slug}.png"
    episodes = []
    for i in range(n):
        last = slug == LAST_SLUG and i == LAST_INDEX
        guid = guid_for(slug, i)
        duration = LAST_DURATION_MS // 1000 if last else 1800 + (i * 137) % 5400
        episodes.append({
            "guid": guid,
            "title": LAST_TITLE if last else ep_title(i, title),
            "pubDate": f"2026-{(i % 12) + 1:02d}-1{i % 9}T08:00:00Z",
            "durationSec": duration,
            "enclosureUrl": f"{BASE_URL}/audio/last.wav" if (last or (slug == qslug and i in qidx))
            else f"https://example.invalid/{slug}/{i}.mp3",
            "enclosureType": "audio/wav" if (last or (slug == qslug and i in qidx)) else "audio/mpeg",
            "sizeBytes": 31_000_000,
            "description": notes(i, title),
        })
        finished = i < n * 0.18
        pos = duration * 1000 if finished else 0
        if last:
            pos, finished = LAST_POSITION_MS, False
        elif slug in ("feeds_megaphone_fm-ledger0001", "world_in_motion") and i % 11 == 3:
            pos = duration * 1000 // 3  # some in-progress listens
        states.append({
            "slug": slug, "guid": guid, "positionMs": pos, "durationMs": duration * 1000,
            "speed": 1.25 if pos else 1.0, "finished": finished,
            "updatedAt": "2026-11-22T12:00:00Z", "lastSync": "2026-11-22T12:00:00Z",
        })
    feeds.append((slug, title, cover, episodes))

pref("subs", "subs", json.dumps(subs_list))
pref("episodes", "states", json.dumps(states))
pref("queue", "queue", json.dumps([{"slug": QUEUE[0], "guid": guid_for(QUEUE[0], i)} for i in QUEUE[1]]))
pref("downloads", "downloads", "[]")
# The pointer + card, exactly as v303's LastPlayedStore writes them.
pref("lastplayed", "lastPlayed", json.dumps({
    "slug": LAST_SLUG, "guid": guid_for(LAST_SLUG, LAST_INDEX), "savedAtMs": 1764000000000,
    "title": LAST_TITLE, "podcast": SUBS[0][1], "coverUrl": f"{APP_FILES_URL}/covers/{LAST_SLUG}.png",
    "positionMs": LAST_POSITION_MS, "durationMs": LAST_DURATION_MS, "finished": False,
}))
for slug, title, cover, episodes in feeds:
    with open(os.path.join(fp, slug + ".json"), "w") as f:
        json.dump({"title": title, "coverUrl": cover, "fetchedAtMs": 1764000000000, "episodes": episodes}, f)
    # Same episodes as RSS (what a feed refresh over loopback re-fetches).
    items = "".join(
        f"<item><title>{escape(ep['title'])}</title><guid>{escape(ep['guid'])}</guid>"
        f"<pubDate>{ep['pubDate']}</pubDate><itunes:duration>{ep['durationSec']}</itunes:duration>"
        f"<enclosure url=\"{escape(ep['enclosureUrl'])}\" type=\"{ep['enclosureType']}\" length=\"{ep['sizeBytes']}\"/>"
        f"<description>{escape(ep['description'])}</description></item>\n"
        for ep in episodes)
    with open(os.path.join(xfeeds, slug + ".xml"), "w") as f:
        f.write('<?xml version="1.0" encoding="UTF-8"?>\n'
                '<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel>\n'
                f'<title>{escape(title)}</title><link>https://example.org/{slug}</link>'
                f'<description>bench fixture</description><itunes:image href="{cover}"/>\n{items}</channel></rss>\n')

wav(os.path.join(xaudio, "last.wav"), 1800)
size = sum(os.path.getsize(os.path.join(r, f)) for r, _, fs in os.walk(app) for f in fs)
print(f"seeded: {len(SUBS)} subs, {sum(s[2] for s in SUBS)} feed episodes, {len(states)} states "
      f"({sum(1 for s in states if s['finished'])} finished), {size / 1e6:.1f} MB")
print(f"LAST_TITLE={LAST_TITLE}")
print(f"LAST_POSITION_MS={LAST_POSITION_MS}")
