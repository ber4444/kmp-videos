#!/usr/bin/env bash
# Build the production Wasm bundle and publish it to Fly.io (web/fly.toml).
#
#   tools/deploy_web.sh            # build + deploy
#   tools/deploy_web.sh --no-build # deploy an existing production dist
#
# Requires flyctl and a logged-in Fly.io account (or FLY_API_TOKEN).
# Create the app once with: fly apps create apollo-videos-web
set -euo pipefail

repo="$(cd "$(dirname "$0")/.." && pwd)"
dist="$repo/composeApp/build/dist/wasmJs/productionExecutable"

if [[ "${1:-}" != "--no-build" ]]; then
  "$repo/gradlew" -p "$repo" :composeApp:wasmJsBrowserDistribution
fi

if [[ ! -f "$dist/index.html" || ! -f "$dist/composeApp.js" ]]; then
  echo "No production Wasm distribution at $dist; run without --no-build." >&2
  exit 1
fi

stage="$(mktemp -d)"
trap 'rm -rf "$stage"' EXIT
cp "$repo/web/Caddyfile" "$stage/"
mkdir "$stage/site"
rsync -a --exclude '*.map' "$dist/" "$stage/site/"

flyctl deploy "$stage" --config "$repo/web/fly.toml" --remote-only
