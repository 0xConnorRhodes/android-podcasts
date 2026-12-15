# Podcasts (Android)

A podcast player for Android: RSS and video channel subscriptions, downloads,
preamp gain, clips, and optional CouchDB playback sync. Kotlin and
Jetpack Compose on Media3/ExoPlayer.

## Functions

- **Subscriptions**: paste an RSS feed URL, an Apple Podcasts show link
  (resolved on the phone through the public iTunes lookup API), or a
  video channel URL. Video channels register through a private feed
  server you configure in Settings (it turns the channel into a feed);
  without one configured, the video channel path stays hidden and RSS and
  Apple links work as normal.
- **Downloads**: per-episode download (resume with Range + ETag,
  re-derived from the `.part` file after process death, WorkManager
  foreground worker), optional per-podcast auto-download with an
  unmetered-only guard.
- **Playback**: variable speed, skip silence, per-podcast preamp gain
  (applied at playback time — nothing is re-encoded), skip-first /
  skip-last windows, chapter support where the feed carries them, clip
  export (trim + transcode to m4a) with a share target.
- **Inbox and lists**: a New inbox across all subscriptions with filter
  chips (including a Starred chip), per-podcast filters (show/hide
  episodes matching a string, in titles or show notes), per-podcast
  sort order, archive, folders, a grid or list subscription view, and a
  queue you can reorder by drag (including on foldables, where the
  layouts re-flow).
- **Sync (optional)**: positions, speed, finished/starred flags,
  subscriptions, and the shared queue/now-playing doc sync through a
  CouchDB database of your own, local-first — offline state is the
  truth and catches up when online, with a pull guard so a stale server
  doc never rewinds the playhead. Off until you configure it.
- **Wear OS**: transport commands from a paired watch map to the
  phone's playback through the media session.
- **Local diagnostics (optional, off by default)**: app events and
  crash records append to a file in the app's own storage. Nothing
  leaves the device.

## Server settings

Everything the app talks to is user-entered on device (Settings) and
nothing is baked into the build:

- **Sync (CouchDB)**: server URL, database, username, and password
  (Keystore-encrypted at rest). Sync runs once every field is set and
  stays off until then. The app authenticates with basic auth against
  that database — use a scoped CouchDB user, not a server admin.
- **Feed server (optional)**: base URL + API key for a private server
  that registers video channels (`POST <base>/feeds/channels`) and
  serves the resulting feeds. The API key header is only ever sent to
  URLs under that base.
- **Local diagnostics**: off by default; when on, events and crash
  records append to `files/telemetry/events.jsonl` on the device.

Settings persist across app updates (same applicationId + signing key).

## Build

Standard Android Gradle project (JDK 17, AGP 8.x, compileSdk 35):

```
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
```

No secrets or local configuration are needed to build. Unit tests run
on the JVM (Robolectric where Android framework bits are needed); the
e2e scenarios under `scripts/android-e2e/` drive the built APK on an
emulator or device against local fixture servers only.

## Licence

MIT. See [LICENSE](LICENSE).
