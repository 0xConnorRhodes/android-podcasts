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

PROFILE=real switches to the library as measured on 2026-11-27 (the New
page OOM incident): 27 subscriptions, ~13,200 cached episodes, ~35 MB of
feed-cache JSON (the 17-new-page-cold bench). The default profile is the
2026-11-23 shape the 99-cold-start-bench thresholds were set against.
"""
import json
import os
import random
import shutil
import struct
import sys
import zlib
from datetime import datetime, timedelta, timezone
from urllib.parse import quote
from xml.sax.saxutils import escape

OUT, APP_FILES_URL, BASE_URL = sys.argv[1], sys.argv[2], sys.argv[3]
PROFILE = os.environ.get("PROFILE", "v303")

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
# The benchmark profile: a large subscription list ( infra-
# podcasts) with its feed's episode count and the size of the JSON cache
# the app derives from it (fetched + measured that day; the two /feeds
# channel feeds need the api key, so their sizes are estimated from the
# episode count at the median bytes/episode of the measured feeds).
REAL = [
    # slug, title, source, episodes, cache MB
    ("feeds_megaphone_fm-ledger0001", "The Daily Ledger", "rss", 2527, 2.1),
    ("world_in_motion", "World in Motion", "channel", 1179, 3.0),
    ("kernel_radio", "Kernel Radio", "rss", 694, 3.0),
    ("tabletop_hours", "Tabletop Hours", "rss", 578, 0.4),
    ("coin_weekly", "Coin Weekly", "rss", 135, 0.5),
    ("screen_time", "Screen Time", "rss", 100, 0.2),
    ("desk_power_users", "Desk Power Users", "rss", 876, 4.4),
    ("strategy_notes", "Strategy Notes", "rss", 228, 0.8),
    ("sidetrack", "The Sidetrack", "rss", 52, 0.1),
    ("sharp_notes", "Sharp Notes", "rss", 298, 0.7),
    ("breaking_build", "Breaking Build", "rss", 67, 0.3),
    ("accidental_desk_podcast", "Accidental Desk Podcast", "rss", 720, 2.9),
    ("fabric", "Fabric", "rss", 596, 1.2),
    ("feeds_megaphone_fm-vergecast", "The Vergecast", "rss", 1125, 3.1),
    ("feeds_npr_org-g-s1-143588", "NPR News Now", "rss", 13, 0.05),
    ("feeds_transistor_fm-oxide-and-friends", "Oxide and Friends", "rss", 193, 0.7),
    ("holy_smoke", "Holy Smoke", "rss", 250, 0.5),
    ("issues_etc_mattingly", "Issues, Etc.", "rss", 300, 0.2),
    ("maiden_mother_matriarch", "Maiden Mother Matriarch", "rss", 303, 0.4),
    ("rss_buzzsprout_com-3195", "Buzzsprout 3195", "rss", 1118, 3.4),
    ("serve_podhome_fm-rss", "Podhome", "rss", 86, 0.2),
    ("the_weekly_loop", "The Weekly Loop", "rss", 547, 5.3),
    ("the_distributist", "The Distributist", "channel", 300, 0.6),
    ("www_omnycontent_com-d", "Omny Playlist", "rss", 21, 0.05),
    ("www_patreon_com-public-rss", "Patreon Public RSS", "rss", 567, 0.5),
    ("feeds_acast_com-public", "Acast Public", "rss", 231, 0.4),
    ("feeds_example_fm-extras", "Example Extras", "rss", 74, 0.2),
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

if PROFILE == "real":
    # 3-tuples here; the source stays on the real subscription (channel feeds
    # are served from the fixture like any other).
    SUBS = [(slug, title, n) for slug, title, _src, n, _mb in REAL]
    SOURCE = {slug: src for slug, _t, src, _n, _mb in REAL}
    CACHE_MB = {slug: mb for slug, _t, _s, _n, mb in REAL}
    # The incident's mini player: the newest ATP episode.
    LAST_SLUG, LAST_INDEX = "accidental_desk_podcast", 719
    LAST_TITLE = "Accidental Desk Podcast 720: Mutually Assured Decompilation"
    QUEUE = ("kernel_radio", (693, 692, 691))
else:
    SOURCE = {}
    CACHE_MB = {}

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


def notes_sized(i, show, target_chars):
    """Show notes of ~target_chars. Real feeds carry ~0.2% non-ASCII
    (curly quotes, accents) — that matters for memory: ART keeps a Java
    string uncompressed (2 bytes/char) when it holds a single non-ASCII
    character, so the real caches occupy about twice their byte size on
    the heap. Sprinkle the same density in."""
    out = []
    n = 0
    while n < target_chars:
        para = notes(i + n, show)
        # one curly quote per ~400 chars
        para = para.replace("'s", "’s").replace("'t ", "’t ")
        out.append(para)
        n += len(para)
    return "".join(out)[:min(target_chars, 20_000)]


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
# Real profile: when each feed's newest episode landed (days ago) and the
# spacing between episodes — sets how many land in the New page's 7-day
# window (the news/shuttle feeds publish daily or more, the weeklies one).
ACTIVE = {
    "accidental_desk_podcast": (7, 2),          # weekly: 1 in the window
    "feeds_megaphone_fm-news_hour": (2.3, 1),   # 3/week
    "feeds_example_npr_org-headlines": (0.5, 0.1),  # hourly headlines
    "www_omnycontent_com-show": (1, 0.5),
    "tabletop_hours": (3.5, 4),
    "kernel_radio": (7, 5),
    "coin_weekly": (7, 3),
    "desk_power_users": (7, 6),
}
NOW = datetime.now(timezone.utc).replace(microsecond=0)
for slug, title, n in SUBS:
    feed_url = f"{BASE_URL}/feeds/{slug}.xml"
    qslug, qidx = QUEUE
    interval, newest_age = ACTIVE.get(slug, (14, 20 + 5 * (len(subs_list) % 7)))
    desc_chars = 0
    if CACHE_MB:
        desc_chars = max(200, int((CACHE_MB[slug] * 1e6 - n * 350) / n))
    subs_list.append({
        "slug": slug, "title": title, "feedUrl": feed_url, "source": SOURCE.get(slug, "rss"),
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
        if PROFILE == "real":
            # Real feeds date in RFC 1123; newest = newest_age days ago.
            dt = NOW - timedelta(days=newest_age + (n - 1 - i) * interval)
            pub_date = dt.strftime("%a, %d %b %Y %H:%M:%S GMT")
        else:
            pub_date = f"2026-{(i % 12) + 1:02d}-1{i % 9}T08:00:00Z"
        episodes.append({
            "guid": guid,
            "title": LAST_TITLE if last else ep_title(i, title),
            "pubDate": pub_date,
            "durationSec": duration,
            "enclosureUrl": f"{BASE_URL}/audio/last.wav" if (last or (slug == qslug and i in qidx))
            else f"https://example.invalid/{slug}/{i}.mp3",
            "enclosureType": "audio/wav" if (last or (slug == qslug and i in qidx)) else "audio/mpeg",
            "sizeBytes": 31_000_000,
            "description": notes_sized(i, title, desc_chars) if PROFILE == "real" else notes(i, title),
        })
        # Real profile: ~3,300 states — listening history covers the older
        # quarter of each archive (plus the last-played episode itself).
        has_state = True
        if PROFILE == "real":
            has_state = i < n * 0.25 or last
        if not has_state:
            continue
        finished = i < n * (0.06 if PROFILE == "real" else 0.18)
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

last_title_podcast = next(t for s, t, _n in SUBS if s == LAST_SLUG)
# The server side of the library, as the fake CouchDB serves it
# (couch-fixture.py): the sub docs plus the episode-progress history the
# phone would pull on open. Real profile: the phone's own states are the
# local ones (i < 0.25n, already on the device) and a slice it has NEVER
# pulled (0.25n <= i < 0.38n, device migration-podcast_player — the v1
# podcast_player history merged into podcasts-sync, 1,729 docs on
# 2026-11-27 vs 3,296 local states). SyncEngine.pull adopts each of those
# one flow emission at a time, so opening New during that pull is exactly
# the incident's burst. Everything older than the local writes: the
# already-known docs never re-adopt.
couch_docs = []
for slug, title, n in SUBS:
    couch_docs.append({
        "_id": "sub:" + quote(slug, safe=""), "_rev": "3-abc", "type": "sub",
        "slug": slug, "title": title, "feedUrl": f"{BASE_URL}/feeds/{slug}.xml",
        "source": SOURCE.get(slug, "rss"), "autoDownload": False,
        "addedAt": "2026-01-15T10:00:00Z", "updatedAt": "2026-11-18T09:00:00Z",
        "deleted": False, "archived": False, "device": "foldable phone",
    })
    server_frac = 0.38 if PROFILE == "real" else 1.0
    for i in range(int(n * server_frac)):
        duration = LAST_DURATION_MS // 1000 if (slug == LAST_SLUG and i == LAST_INDEX) else 1800 + (i * 137) % 5400
        migration = PROFILE == "real" and i >= n * 0.25
        finished = i < n * 0.18
        couch_docs.append({
            "_id": "ep:" + quote(f"{slug}\t{guid_for(slug, i)}", safe=""), "_rev": "2-abc",
            "type": "ep", "slug": slug, "guid": guid_for(slug, i),
            "positionMs": duration * 1000 if finished else 0,
            "durationMs": duration * 1000, "speed": 1.0, "finished": finished,
            "device": "migration-podcast_player" if migration else "foldable phone",
            "updatedAt": "2026-09-15T00:00:00Z" if migration else "2026-11-20T09:00:00Z",
        })
os.makedirs(os.path.join(fix, "couch"))
with open(os.path.join(fix, "couch", "all_docs.json"), "w") as f:
    json.dump(couch_docs, f)
n_adopt = sum(1 for d in couch_docs if d.get("device") == "migration-podcast_player")

pref("subs", "subs", json.dumps(subs_list))
pref("episodes", "states", json.dumps(states))
pref("queue", "queue", json.dumps([{"slug": QUEUE[0], "guid": guid_for(QUEUE[0], i)} for i in QUEUE[1]]))
pref("downloads", "downloads", "[]")
# The pointer + card, exactly as v303's LastPlayedStore writes them.
pref("lastplayed", "lastPlayed", json.dumps({
    "slug": LAST_SLUG, "guid": guid_for(LAST_SLUG, LAST_INDEX), "savedAtMs": 1764000000000,
    "title": LAST_TITLE, "podcast": last_title_podcast, "coverUrl": f"{APP_FILES_URL}/covers/{LAST_SLUG}.png",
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
      f"({sum(1 for s in states if s['finished'])} finished), {size / 1e6:.1f} MB; "
      f"server: {len(couch_docs)} docs, {n_adopt} to adopt on the first pull")
print(f"LAST_TITLE={LAST_TITLE}")
print(f"LAST_POSITION_MS={LAST_POSITION_MS}")
