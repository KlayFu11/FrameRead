#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"
VERSION=RELEASE.2025-09-07T16-13-09Z
EXPECTED=7c5bd8512c6e966455b1d198209358b2d191c77a83ab377c4073281065fb855f
CACHE="$ROOT/runtime/minio-build"
mkdir -p "$CACHE"

verified() {
  [[ -f "$1" ]] && printf '%s  %s\n' "$EXPECTED" "$1" | sha256sum --check --status
}

if ! verified "$CACHE/minio"; then
  curl --location --fail --silent --show-error --connect-timeout 10 --max-time 300 \
    --speed-time 30 --speed-limit 1024 --continue-at - --output "$CACHE/minio.download" \
    "https://github.com/minio/minio/releases/download/$VERSION/minio.linux-amd64.$VERSION"
  verified "$CACHE/minio.download" || { echo 'Official MinIO checksum mismatch' >&2; exit 1; }
  mv "$CACHE/minio.download" "$CACHE/minio"
fi
echo 'Official MinIO release binary SHA-256 verified.'
docker build --tag "frameread/minio:$VERSION" --file "$ROOT/docker/minio/Dockerfile" "$CACHE"
docker run --rm "frameread/minio:$VERSION" --version
echo "Use MINIO_IMAGE=frameread/minio:$VERSION in the local .env file."
