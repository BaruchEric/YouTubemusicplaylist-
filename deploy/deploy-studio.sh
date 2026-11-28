#!/usr/bin/env bash
# Publish the Kotlin/Wasm distribution alongside the root React app.
set -euo pipefail
cd "$(dirname "$0")/.."
host=${MINI_HOST:-macmini-ts}
base=/opt/stacks/cratesync/studio
case "${1:-}" in
    "") ./gradlew :composeApp:wasmJsBrowserDistribution ;;
    --built) ;;
    *) echo "Usage: $0 [--built]" >&2; exit 2 ;;
esac
dist=composeApp/build/dist/wasmJs/productionExecutable
for file in index.html cratesyncWeb.js firebase-applet-config.json; do
    test -s "$dist/$file"
done
compgen -G "$dist/*.wasm" > /dev/null
manifest=$(mktemp)
trap 'rm -f "$manifest"' EXIT
(cd "$dist" && find . -type f ! -name '*.map' | LC_ALL=C sort | while IFS= read -r asset; do
    shasum -a 256 "$asset"
done) > "$manifest"
release=$(shasum -a 256 "$manifest" | cut -d' ' -f1)
stage=$(ssh "$host" "mkdir -p $base/releases && mktemp -d $base/stage.XXXXXXXX")
rsync -az --exclude='*.map' "$dist/" "$host:$stage/"
rsync -az "$manifest" "$host:$stage/SHA256SUMS"
ssh "$host" bash -s -- "$base" "$stage" "$release" <<'REMOTE'
set -euo pipefail
base=$1 stage=$2 release=$3
exec 9>"$base/deploy.lock"
flock 9
trap 'rm -rf "$stage"' EXIT
(cd "$stage" && sha256sum --quiet -c SHA256SUMS)
target="$base/releases/$release"
if [[ ! -d "$target" ]]; then mv "$stage" "$target"; fi
previous=$(readlink "$base/current" || true)
switch_to() {
    ln -s "$1" "$base/.current.$$"
    mv -Tf "$base/.current.$$" "$base/current"
}
# Keep hashed binaries reachable by clients of the pre-versioned Studio entry point.
mkdir -p "$base/legacy-assets"
if [[ -n "$previous" ]]; then
    for asset in "$previous"/*.wasm; do
        legacy="$base/legacy-assets/${asset##*/}"
        if [[ ! -e "$legacy" ]]; then ln "$asset" "$legacy"; fi
    done
fi
switch_to "$target"
verify() {
    local url=http://127.0.0.1:4420/studio
    curl -fsS "$url/" | grep -Fq "<base href=\"/studio/releases/$release/\">" || return 1
    for asset in "$target"/index.html "$target"/cratesyncWeb.js "$target"/firebase-applet-config.json "$target"/*.wasm; do
        cmp -s "$asset" <(curl -fsS "$url/releases/$release/${asset##*/}") || return 1
    done
}
if ! verify; then
    if [[ -n "$previous" ]]; then switch_to "$previous"; else rm "$base/current"; fi
    echo "Studio failed its origin checks. Restored the previous release state." >&2
    exit 1
fi
printf 'Serving Studio release %s at /studio/\n' "$release"
REMOTE
