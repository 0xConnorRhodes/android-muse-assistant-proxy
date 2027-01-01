# Muse Assistant Proxy (Muse Voice)

An Android voice assistant app and on-device remote-command proxy.

The app is the phone's default digital assistant: long-press home
opens a full-screen recording, a tap stops and sends, and the note
is uploaded to the `/wear/voice` endpoint of a voice server you
configure, for transcription and delivery to your assistant. A
voice note can carry attachments taken in the app (any number of
camera photos and one screenshot of the page that was open before
the assistant was invoked), plus any number of extra photos picked
from the device photo reel with the reel button under the
screenshot button. Every attached photo is delivered with the
note, each as its own image file.

The same app is also a remote-command proxy: it receives commands
over Android broadcasts from a launcher app on the phone and
carries out the device-local actions an off-device assistant
cannot do itself. It sends SMS messages (with a per-number
no-ask list, and a confirmation review screen for every other
number) and adds calendar events. Each command's outcome is
published as a result document to a CouchDB database you
configure, so the assistant can read back what actually happened;
results queue on-device while the database is unreachable and
flush on the next command or app open.

## Setup

Nothing about your servers is baked into the build. Install the
APK, then:

1. Set Muse Assistant Proxy as the phone's default digital
   assistant.
2. Open the app once and accept the first-launch permission
   prompts (microphone, camera, notifications).
3. Open Settings (long-press the app icon and tap the Settings
   shortcut) and fill in the two server sections:
   - **Voice server**: the base URL of your voice server and its
     upload token. Until both are set, recordings stay queued on
     the phone and go out once the server is configured.
   - **Results database**: the base URL, database name, username,
     and password of the CouchDB database that receives command
     results. Until all four are set, results queue on the phone.
   The upload token and the database password are stored
   Keystore-encrypted at rest.
4. For the remote-command proxy, grant the SMS, contacts,
   phone-state, and calendar permissions from the same Settings
   screen.
5. **Grant the accessibility permission by hand if you want
   screenshot attachments. This step is required for screenshots
   and Android never offers it as an install prompt.** Go to
   Settings, Accessibility, Installed apps, Muse Assistant
   Proxy, and turn it on. That permission is what lets the app
   capture and attach a screenshot of the page underneath when
   the Screenshot button is tapped. Without it, tapping
   Screenshot reports "Screenshot blocked" and attaches nothing.

   The same grant can be done over ADB instead:

   ```
   adb shell settings put secure enabled_accessibility_services com.connor.musevoice/.MuseScreenshotAccessibilityService
   adb shell settings put secure accessibility_enabled 1
   ```

## Settings import over ADB

The same settings bundle the in-app import takes (Settings > Import
settings) can be applied over adb, so a script or agent can bootstrap a
fresh install without touching the screen. Two surfaces, both explicit
component only (no intent filters):

```sh
# silent path (needs the one-time grant; result bundle + logcat):
adb shell content call --uri content://.adbimport \
    --method import --arg "$(cat settings-blob.json)"

# or the approval screen (field names only, one Import tap):
adb shell am start -n /.AdbImportActivity \
    --es content "$(cat settings-blob.json)"

adb logcat -d -s AdbSettingsImport
```

(The blob is passed as one device-side command with the JSON in single
quotes; `--es path /path/on/device` also works when the file is
somewhere the app can read — its own dirs only, on modern Android.)

How it stays safe:

- Only the adb shell (or root) can reach the silent path: a provider
  call carries the sender's Binder uid, and the provider refuses every
  other caller outright, so no other app on the device can trigger an
  import, silently or with a tap.
- The silent path additionally needs the one-time grant: "Allow future
  ADB imports without asking" on the approval screen (or Allow/Revoke
  in the import section), flipped in person once. Without it the
  provider refuses with `reason=needs_grant`, and the screen always
  shows the field-names-only summary and the same one approval tap as
  the in-app import — an activity cannot verify who started it, so
  the tap is the gate there.
- Values never reach the screen or the log: summaries name fields,
  results name sections plus the raw probe outcome (OK (HTTP 200) or
  the same error the section's own Test connection button shows).
  A malformed file's error is shown raw on screen; the logcat line
  carries the reason only.
- After applying, the filled sections are probed exactly like the
  in-app import and the raw outcomes are shown; the content call
  returns `result=applied|rejected`, `reason=…`, `fields=…` (sorted),
  and `test.<section>=ok|fail`, and logcat carries `RESULT APPLIED
  fields=…`, `TEST <section> ok|fail`, and `RESULT REJECTED reason=…`
  under the `AdbSettingsImport` tag for scripts to read.

Threat model, plainly: ADB access on an unlocked, authorized device is
already game over for anything on it, so the gate is not against adb
itself — it is against every other app on the device (which can never
reach this surface) and against a rogue adb host applying settings
silently (which needs the one-time grant, granted on the screen, in
person). Rotate a token, revoke the grant, and a stale host is back to
needing the tap.

## Building

JDK 17 plus an Android SDK with platform 35 and build-tools
35.0.0. With Nix, `shell.nix` provides both:

```
nix-shell --run './gradlew :app:assembleDebug'
nix-shell --run './gradlew :app:testDebugUnitTest'
```

## TLS on old Android

Below Android 10 the app replaces the platform TLS stack in process:
the Conscrypt security provider plus a trust manager built from a
bundled copy of the Mozilla root CA set
(`app/src/main/assets/tls/mozilla-roots.pem`). Android 7 to 9 need
both: their platform stack cannot negotiate current ECDSA server
certificates and their root store lacks current roots. On Android 10
and newer the platform stack is used exactly as before (see
`data/Tls.kt`). Refresh the bundled roots with
`scripts/refresh-mozilla-roots.sh`; provenance and the refresh
procedure are documented in `docs/bundled-tls-roots.md`.

End-to-end scenarios live in `scripts/android-e2e/`; each
scenario's header says what it needs on the host, and the shared
library (`scripts/android-e2e/lib.sh`) documents the environment
variables the scenarios take their server addresses and
credentials from.

See `CHANGELOG.org` for the version history.
