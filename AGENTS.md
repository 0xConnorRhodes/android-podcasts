# podcasts (Android, Kotlin)

Podcast player: RSS / video channel / Apple Podcasts subscriptions, episode
downloads, per-podcast preamp gain, clip export, Wear transport, and
optional CouchDB playback sync. `applicationId com.connor.podcasts2`
(on-device identity — it predates the Podcasts 2 → Podcasts rename and
must never change, or installs stop being updates).

## Layout

```
app/src/main/java/com/connor/podcasts/
  net/                 # FeedFetcher (feeds + feed server), SyncApi (CouchDB REST),
                       # NetworkMonitor (live connectivity, not a boot-time snapshot)
  data/                # Stores: subscriptions, episodes, feeds cache, queue,
                       # last-played, folders, seek history, settings
                       # (SettingsStore: sync + feed server + diagnostics,
                       # secrets Keystore-encrypted via KeystoreCipher)
  sync/                # SyncEngine (local-first pull/push, reconcile guard),
                       # PlayerStateSync (the shared `player:state` doc),
                       # BeforePlayReconcile, PlayerStateDoc
  player/              # PlayerConnection (Media3), PlaybackService, skip policy,
                       # chapters, stall watchdog, Wear skip mapping, remote adopt
  download/            # DownloadEngine (Range resume) + WorkManager worker (the
                       # only owner of episode transfers)
  clip/                # Clip export: trim + transcode to m4a (Media3 transformer)
  telemetry/           # Local diagnostics: events + crash records to a file on
                       # the device only, off by default (Telemetry.kt)
  ui/                  # Compose screens: home, podcast, player, queue, New inbox,
                       # archive, folders, settings, clip sheet, add-feed dialog
  remote/              # RemoteCommandActivity: the signed-permission "play"
                       # trampoline an external launcher can fire
app/src/e2etest/       # e2etest-build-only test hooks (command receiver,
                       # audio-focus probe) — in no released variant
app/src/test/          # JVM unit tests (Robolectric where framework bits are needed)
scripts/android-e2e/   # e2e scenarios + fixture servers (lib.sh is the shared
                       # helper library; fixtures are fully local: a fake CouchDB,
                       # a synthesized media library, a loopback http server)
scripts/bin/run-checks # the push gate: a thin pointer to the central check suite
```

## Invariants worth keeping

- `applicationId com.connor.podcasts2` and the signing key are the
  install identity: changing either turns every update into a fresh
  install and wipes on-device data.
- The build bakes no server settings. Sync and the feed server are
  user-entered in Settings (password/API key Keystore-encrypted);
  anything that needs a server must follow that pattern, not add a
  BuildConfig field.
- Telemetry (telemetry/Telemetry.kt) has no network client: events and
  crash records go to files/telemetry/events.jsonl on the device only,
  behind the off-by-default Settings toggle.
- Sync is local-first and best-effort: the pull's reconcile guard means
  this device's own pushes never read as "newer remote", and a newer
  remote doc adopts flags wholesale but never rewinds the playhead.
  Don't weaken that guard without the starred/pull-guard tests.
- The e2e fixtures are fully local (127.0.0.1 over adb reverse); a
  scenario that reaches any real server is a bug.

## Working on it

```
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest        # the JVM suite
scripts/bin/run-checks                  # the push gate (full check on demand)
```

Version lives in gitignored version.properties (read at configure
time); releases bump it through the estate's release tooling, which
also commits the changelog.org entry.

Changelog: changelog.org, newest first, one entry per shipped change.
