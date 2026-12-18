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

## Building

JDK 17 plus an Android SDK with platform 35 and build-tools
35.0.0. With Nix, `shell.nix` provides both:

```
nix-shell --run './gradlew :app:assembleDebug'
nix-shell --run './gradlew :app:testDebugUnitTest'
```

End-to-end scenarios live in `scripts/android-e2e/`; each
scenario's header says what it needs on the host, and the shared
library (`scripts/android-e2e/lib.sh`) documents the environment
variables the scenarios take their server addresses and
credentials from.

See `CHANGELOG.org` for the version history.
