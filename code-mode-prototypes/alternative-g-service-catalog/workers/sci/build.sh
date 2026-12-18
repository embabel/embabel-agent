#!/bin/sh
# Stage a minimal, read-only mount for a Linux x86-64 worker.
set -eu

if [ "$#" -ne 1 ]; then
  echo "Usage: $0 OUTPUT_DIRECTORY" >&2
  exit 2
fi

here=$(CDPATH='' cd "$(dirname "$0")" && pwd)
dst=$1
version=1.13.232
archive="babashka-$version-linux-amd64-static.tar.gz"
sha256=37fac9e46e36c6675a91154f047c19d5924085c9f9b99c93f602db6c3671e571

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
curl --fail --silent --show-error --location --proto '=https' --retry 2 \
  "https://github.com/babashka/babashka/releases/download/v$version/$archive" \
  --output "$tmp/$archive"
(
  cd "$tmp"
  if command -v sha256sum >/dev/null 2>&1; then
    printf '%s  %s\n' "$sha256" "$archive" | sha256sum -c -
  else
    printf '%s  %s\n' "$sha256" "$archive" | shasum -a 256 -c -
  fi
  tar -xzf "$archive" bb
)
mkdir -p "$dst"
install -m 0755 "$tmp/bb" "$dst/bb"
install -m 0644 "$here/worker.clj" "$dst/worker.clj"
