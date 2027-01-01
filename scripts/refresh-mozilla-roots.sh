#!/usr/bin/env bash
# Refresh the bundled TLS root certificate store
# (app/src/main/assets/tls/mozilla-roots.pem).
#
# Source: the Mozilla CA certificate bundle curl publishes at
# https://curl.se/ca/cacert.pem, the set Firefox ships. The download is
# fetched over HTTPS and verified against the publisher's SHA-256 file
# before anything is installed, so a tampered or truncated download
# cannot land.
#
# A refresh is mechanical: run this script, review the diff (certificates
# added and removed), then build and release as usual. No code changes
# are needed for a refresh; the app parses whatever certificates the
# bundle carries at startup. If the checksum file ever disagrees with
# the download, the script fails and installs nothing.
#
# The installed asset is the verified bundle stripped to bare PEM
# (certificate blocks only): the Mozilla header comment would make both
# the JVM and the Android certificate factories read the file as a
# PKCS#7 structure and yield zero certificates. The .sha256 sidecar
# pins the upstream bundle the asset came from, not the stripped file.
set -euo pipefail

dest="$(cd "$(dirname "$0")/.." && pwd)/app/src/main/assets/tls"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

curl -fsSL -o "$tmp/cacert.pem" https://curl.se/ca/cacert.pem
curl -fsSL -o "$tmp/cacert.pem.sha256" https://curl.se/ca/cacert.pem.sha256
(cd "$tmp" && sha256sum -c cacert.pem.sha256)

# Strip to certificate blocks only (pure PEM).
awk '/BEGIN CERTIFICATE/{keep=1} keep{print} /END CERTIFICATE/{keep=0}' \
    "$tmp/cacert.pem" > "$tmp/mozilla-roots.pem"
grep -q "BEGIN CERTIFICATE" "$tmp/mozilla-roots.pem"

mkdir -p "$dest"
mv "$tmp/mozilla-roots.pem" "$dest/mozilla-roots.pem"
cp "$tmp/cacert.pem.sha256" "$dest/mozilla-roots.pem.sha256"

echo "Refreshed $dest/mozilla-roots.pem:"
echo "  $(grep -c 'BEGIN CERTIFICATE' "$dest/mozilla-roots.pem") certificates"
echo "  upstream bundle sha256 $(cut -d' ' -f1 "$dest/mozilla-roots.pem.sha256")"
