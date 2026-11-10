# Podcasts

The v2 podcast stack: subscribe to feeds, download episodes straight to
each device, adjust volume with a preamp slider instead of re-encoding,
and keep playback progress in sync between the phone and Emacs.

## The phone app

- **Add a podcast**: tap **+** and paste a URL.
  - An RSS feed URL subscribes directly. The app fetches the feed and
    downloads episodes from the podcast's own host; the server is never
    in the path.
  - A video channel URL (e.g. `https://www.youtube.com/@WorldInMotion`)
    registers the channel with the server, which turns it into a private
    RSS feed and hands it back. From then on it behaves exactly like any
    other podcast — same list, same play button, same sync. yt-dlp runs
    on the server only; the phone just downloads a file.
  - An Apple Podcasts link (e.g. `https://podcasts.apple.com/us/podcast/the-vergecast/id430333725`)
    resolves to the show's real RSS feed on the phone, via the public
    iTunes lookup API, then subscribes like a plain RSS URL. The server
    is never in the path.
- **Downloads**: tap the download icon on an episode. Play on an
  undownloaded episode and it downloads first. Files live in the app's
  private storage and are deleted from the podcast screen.
- **Auto-download**: off by default. Toggle it per podcast (the plan is
  to keep this manual; see Settings for the unmetered-only guard).
- **Episode filter**: per podcast, under the list's filter menu
  ("Content filter…"): show only, or hide, episodes whose title or show
  notes contain a string (e.g. keep just the Sample Host episodes of
  Issues, Etc.). Syncs on the subscription; applies to the podcast list,
  the New inbox, and auto-download. Episodes stay cached, so blanking the
  filter brings them back with no refetch.
- **Sort order**: per podcast, in the same filter menu ("Sort order":
  Newest first / Oldest first). Until you pick one, episodes stay in the
  feed's own order; the pick is remembered per podcast on this device and
  re-sorts the list immediately.
- **Preamp**: Settings holds a global default dB slider; the `dB` button
  on a podcast screen sets that podcast's override. Volume is adjusted at
  playback time, so nothing is ever re-encoded and you can change your
  mind anytime.
- **Skip silence**: a chip on the player screen, on by default.
- **Remembers what you were playing**: the last episode (and its position)
  survives app restarts, days of inactivity, and app updates. On open the
  app restores it paused, ready to continue; it is never cleared
  automatically. Finished episodes don't come back on open.
- **Progress sync**: positions, speed, and finished marks sync through
  CouchDB (`podcasts-sync`), shared with the Emacs client below.
  Works offline — local state is the truth and catches up when online.
- Unsubscribing removes the podcast from every synced device.

## Emacs

`the desktop client command` lists the same subscriptions. `RET` on a podcast shows its
episodes; `RET` plays (downloading first if needed), `d` downloads, `D`
deletes the local file, `f` toggles finished, `g` refreshes. mpv applies
the podcast's preamp gain and syncs progress into the same database, so
you can stop on the phone and resume at the desk.

Episodes cache under `~/Music/Podcasts2`.

## How video channel works (for reference)

Channels are listed in `channels.yaml` on the desktop machine. The api
server serves each one as a private RSS feed (`/feeds/<slug>.xml`),
and enclosures point at `/files/<slug>/<videoId>`, which streams a
cached copy or fetches it with yt-dlp on demand (the app shows it as a
running download). A nightly job (`feed-fetch.service`, 03:30)
pre-downloads new uploads so most downloads are instant, and marks
existing videos known instead of backfilling a new channel — old episodes
are fetched only when you tap them.

You normally never touch that file, because pasting a video channel URL into
the app's Add dialog calls `POST /feeds/channels`, which appends to the
registry and returns the feed. The next nightly run picks the channel up.

## Where things live

| What | Where |
|---|---|
| Phone downloads | app private storage (`Android/data/com.connor.podcasts2/`) |
| Emacs downloads | `~/Music/Podcasts2` (on the desktop) |
| Server audio cache | `cache/<slug>/` |
| Channel registry | `channels.yaml` |
| Sync database | CouchDB `podcasts-sync` |
| Private feed URL | `https://api.example.com/feeds/<slug>.xml` |

## Related code

- App: this directory
- Api endpoints: `apps/feed-server/modules/feeds.py`
- Nightly pre-fetch: `apps/cli/feed-fetch/` (`modules/services/feed-fetch.nix`)
- Emacs client: `configs/emacs/lisp/desktop-client.el`
- mpv progress sync: `configs/mpv/scripts/desktop-sync.lua`
- Design doc: `plans/implemented/podcasts-v2.md`

Renamed from "Podcasts 2" to "Podcasts" (2026-11): directory, Kotlin
package, and launcher label. The Android applicationId is still
`com.connor.podcasts2` on purpose — it's the on-device identity, so
releases install as updates over the existing app and local data
survives. Likewise `podcasts-sync`, the `/feeds/*` api endpoints,
and `~/Music/Podcasts2` keep their old names so sync and the Emacs
client keep working.

The v1 stack (the v1 server + syncthing + the v1 player) was retired in
67f6cc7 and archived to CouchDB `infra-agent_skills`
(android_podcast_player).
