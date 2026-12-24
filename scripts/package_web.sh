#!/usr/bin/env bash
set -euo pipefail

# Build the web gateway (WebGateway/) as static programs for x86-64 and ARM64
# and bundle them with the compose file, ready to drop on a NAS. Needs cargo,
# cargo-zigbuild (pip install ziglang cargo-zigbuild) and the two musl targets
# (rustup target add x86_64-unknown-linux-musl aarch64-unknown-linux-musl).
# Output lands in dist/web/.

project_root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$project_root"

latest_tag="$(git describe --tags --abbrev=0 2>/dev/null || true)"
version="${HREMOTE_VERSION:-${latest_tag#v}}"
version="${version:-0.0.0}"

out="$project_root/dist/web"
stage="$out/hremote-web"
rm -rf "$out"
mkdir -p "$stage"

for arch in x86_64 aarch64; do
  echo "Building hremote-web $version ($arch)…"
  ( cd WebGateway && cargo zigbuild --release --locked --target "$arch-unknown-linux-musl" )
  cp "WebGateway/target/$arch-unknown-linux-musl/release/hremote-web" "$stage/hremote-web-$arch"
done
cp WebGateway/compose.yaml "$stage/compose.yaml"
cp WebGateway/README.md "$stage/README.md"

( cd "$out" && zip -qr "hremote-web-$version.zip" hremote-web && cp "hremote-web-$version.zip" hremote-web.zip )
( cd "$out" && sha256sum "hremote-web-$version.zip" hremote-web.zip > SHA256SUMS-web.txt )
rm -rf "$stage"
echo "Packaged:"
ls -la "$out"
