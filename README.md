# Muse Assistant Proxy (Muse Voice)

Connor's phone voice assistant app. It is the phone's default digital
assistant: long-press home opens a full-screen recording, tap stops and
sends, and the note is uploaded to `/wear/voice` for transcription and
delivery to Muse. A voice note can carry attachments taken in
the app (any number of camera photos and one screenshot of the page
that was open before the assistant was invoked), plus any number of
extra photos picked from the device photo reel with the reel button
under the screenshot button. Every attached photo is delivered with
the note, each as its own image file.

## Setup on a new phone

1. Install the APK.
2. Set Muse Assistant Proxy as the phone's default digital assistant.
3. Open the app once and accept the first-launch permission prompts
   (microphone, camera, notifications).
4. **Grant the accessibility permission by hand. This step is required
   for screenshots and Android never offers it as an install prompt.**
   Go to Settings, Accessibility, Installed apps, Muse Assistant
   Proxy, and turn it on. That permission is what lets the app capture
   and attach a screenshot of the page underneath when the Screenshot
   button is tapped. Without it, tapping Screenshot reports
   "Screenshot blocked" and attaches nothing.

   The same grant can be done over ADB instead:

   ```
   adb shell settings put secure enabled_accessibility_services com.connor.musevoice/.MuseScreenshotAccessibilityService
   adb shell settings put secure accessibility_enabled 1
   ```

See `changelog.org` for the version history and `learnings/` for
implementation notes.
