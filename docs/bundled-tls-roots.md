# Bundled TLS roots: provenance and refresh

The app bundles the Mozilla root CA certificate set as a PEM asset at
`app/src/main/assets/tls/mozilla-roots.pem` and builds its TLS trust
manager from it (`data/Tls.kt`), paired with the Conscrypt security
provider installed at app startup.

## Why both are needed

The app's minSdk is 24 (Android 7.0). Android 7 has two independent TLS
gaps against a modern server:

1. Its platform TLS stack cannot negotiate current ECDSA server
   certificates. The server's edge certificate renewed as ECDSA P-384 on
   2026-12-31 and every connection from Android 7 died during the
   handshake, before any HTTP request was sent. Conscrypt
   (`org.conscrypt:conscrypt-android`) replaces the TLS implementation
   for the whole process and fixes this part.
2. Its platform root store lacks the current generation of root CAs (for
   example ISRG Root X1), so even with Conscrypt, certificate validation
   fails. The trust manager must therefore come from the bundled roots,
   not the platform store.

Both are wired in `data/Tls.kt`, gated by Android version: on API 29 and
above nothing is applied (the platform TLS stack and platform root store
stay exactly as they are, so modern devices are unaffected beyond APK
size); below API 29, `install()` inserts Conscrypt at the top of the
provider list, builds the trust manager from the asset, and makes the
resulting socket factory the process default for `HttpsURLConnection`,
which covers every HTTP client this app has: the voice upload
(UploadWorker) and the CouchDB results path (SmsResults). OkHttp's
default hostname verification is not in play here (no OkHttp); the
platform's default hostname verifier stays active. Nothing anywhere
accepts all certificates or names. If the setup fails below API 29,
startup continues on the platform stack.

## Where the bundle comes from

`mozilla-roots.pem` is the curl project's packaging of the Mozilla root
CA set, downloaded from:

    https://curl.se/ca/cacert.pem

It is generated weekly from Mozilla's NSS `certdata.txt` (the same source
Firefox uses). Each download has a published SHA-256 beside it:

    https://curl.se/ca/cacert.pem.sha256

Always verify the hash before committing the asset.

## How to refresh (mechanical)

1. Run the refresh script (it downloads, verifies the hash against the
   published sidecar, strips the Mozilla header, and installs the
   asset + an updated sidecar):

       ./scripts/refresh-mozilla-roots.sh

2. Review the diff (certificates added and removed).
3. `./gradlew testDebugUnitTest`: the `TlsTrustManagerTest` parses the
   asset and asserts it still carries the current generation of roots
   (ISRG Root X1, a Google Trust Services root).

No code changes are needed for a refresh; the app parses whatever
certificates the bundle carries at startup. If the checksum file ever
disagrees with the download, the script fails and installs nothing.

### Why the installed asset is stripped

The curl bundle opens with `##` comment header lines. The JVM's
CertificateFactory reads a stream that does not start with a PEM block
as PKCS#7 and returns ZERO certificates, silently. The refresh script
strips the download to bare certificate blocks before installing it, so
both the JVM tests and any other JVM consumer parse the asset
correctly. The `.sha256` sidecar stays the UPSTREAM bundle's checksum
(what the next refresh verifies against), not the stripped file's.
